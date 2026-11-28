"""Creates a worker to claim runs from the control plane."""

import argparse
import logging
import os
import sys
import threading
import time
from typing import Any, NamedTuple

import requests

DEFAULT_BASE_URL = "http://127.0.0.1:8080"
REQUEST_TIMEOUT_SECONDS = 5
POLL_INTERVAL_SECONDS = 2
STAGE_PAUSE_SECONDS = 3
STAGES = ("plan", "implement", "verify")

# A third of the control plane's default 30s lease, so a run survives one missed beat.
HEARTBEAT_INTERVAL_SECONDS = 10
# Matches the control plane's default lease duration (`agent-runner.lease.duration`); an
# outage the heartbeat can't ride out this long is treated the same as losing the lease.
LEASE_DURATION_SECONDS = 30

log = logging.getLogger(__name__)


class RunLostError(Exception):
    """Raised on 409: the control plane no longer counts this worker as the holder.

    Not retried, because the run is already finished or held by another worker; retrying
    cannot win it back.
    """


class HeartbeatHandle(NamedTuple):
    """Handles for a run's heartbeat thread, returned by `start_heartbeat`."""

    thread: threading.Thread
    stop: threading.Event
    lost: threading.Event


def claim_run(
    session: requests.Session, base_url: str, worker_id: str
) -> dict[str, Any] | None:
    """Claim the next queued run, or return None when there is no work."""
    response = session.post(
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        timeout=REQUEST_TIMEOUT_SECONDS,
    )
    if response.status_code == 204:
        return None
    response.raise_for_status()
    return response.json()


def post_event(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    run_id: str,
    attempt: int,
    stage: str,
    message: str,
) -> None:
    event_body = {"attempt": attempt, "stage": stage, "message": message}
    response = session.post(
        f"{base_url}/api/v1/workers/{worker_id}/runs/{run_id}/events",
        json=event_body,
        timeout=REQUEST_TIMEOUT_SECONDS,
    )
    if response.status_code == 409:
        raise RunLostError(
            f"Post run event failed, run {run_id} is not owned by {worker_id}"
        )
    response.raise_for_status()


def complete_run(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    run_id: str,
    attempt: int,
    status: str,
) -> None:
    completion_body = {"attempt": attempt, "status": status}
    response = session.post(
        f"{base_url}/api/v1/workers/{worker_id}/runs/{run_id}/completion",
        json=completion_body,
        timeout=REQUEST_TIMEOUT_SECONDS,
    )
    if response.status_code == 409:
        raise RunLostError(
            f"Complete run failed, run {run_id} is not owned by {worker_id}"
        )
    response.raise_for_status()


def send_heartbeat(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    run_id: str,
    attempt: int,
) -> None:
    heartbeat_body = {"attempt": attempt}
    response = session.post(
        f"{base_url}/api/v1/workers/{worker_id}/runs/{run_id}/heartbeat",
        json=heartbeat_body,
        timeout=REQUEST_TIMEOUT_SECONDS,
    )
    if response.status_code == 409:
        raise RunLostError(
            f"Heartbeat failed, run {run_id} is not owned by {worker_id}"
        )
    response.raise_for_status()


def _heartbeat_until_stopped(
    base_url: str,
    worker_id: str,
    run_id: str,
    attempt: int,
    stop: threading.Event,
    lost: threading.Event,
) -> None:
    """Runs on its own thread with its own Session, since Session is not thread-safe.

    `stop.wait` doubles as the loop's sleep, so `stop_heartbeat` wakes it right away
    instead of waiting out the rest of the interval. A connection error does not mean
    the lease is lost by itself — the control plane may just be restarting — so the
    thread keeps beating until outages add up to the lease duration, the grace a
    single 409 does not get.
    """
    session = requests.Session()
    unreachable_since: float | None = None
    while not stop.wait(HEARTBEAT_INTERVAL_SECONDS):
        try:
            send_heartbeat(session, base_url, worker_id, run_id, attempt)
            unreachable_since = None
        except RunLostError as error:
            log.warning("%s; heartbeat stopping", error)
            lost.set()
            return
        except requests.ConnectionError:
            unreachable_since = unreachable_since or time.monotonic()
            if time.monotonic() - unreachable_since >= LEASE_DURATION_SECONDS:
                log.warning(
                    "run %s: control plane unreachable past the lease duration", run_id
                )
                lost.set()
                return


def start_heartbeat(
    base_url: str, worker_id: str, run_id: str, attempt: int
) -> HeartbeatHandle:
    stop = threading.Event()
    lost = threading.Event()
    thread = threading.Thread(
        target=_heartbeat_until_stopped,
        args=(base_url, worker_id, run_id, attempt, stop, lost),
        name=f"heartbeat-{run_id}",
        daemon=True,
    )
    thread.start()
    return HeartbeatHandle(thread, stop, lost)


def stop_heartbeat(heartbeat: HeartbeatHandle) -> None:
    heartbeat.stop.set()
    heartbeat.thread.join()


def process_run(
    session: requests.Session, base_url: str, worker_id: str, run: dict[str, Any]
) -> None:
    run_id = run["id"]
    attempt = run["attempt"]
    heartbeat = start_heartbeat(base_url, worker_id, run_id, attempt)
    try:
        for stage in STAGES:
            if heartbeat.lost.is_set():
                raise RunLostError(f"run {run_id}: lease lost while heartbeating")
            post_event(
                session, base_url, worker_id, run_id, attempt, stage, f"Started {stage}"
            )
            log.info("run %s: %s", run_id, stage)
            time.sleep(STAGE_PAUSE_SECONDS)

        if heartbeat.lost.is_set():
            raise RunLostError(f"run {run_id}: lease lost while heartbeating")
        complete_run(session, base_url, worker_id, run_id, attempt, "succeeded")
        log.info("run %s: succeeded", run_id)
    finally:
        stop_heartbeat(heartbeat)


def poll_once(session: requests.Session, base_url: str, worker_id: str) -> None:
    try:
        run = claim_run(session, base_url, worker_id)
    except requests.ConnectionError:
        # Treated as an empty poll, so the worker survives a control plane restart.
        log.warning("control plane unreachable at %s", base_url)
        time.sleep(POLL_INTERVAL_SECONDS)
        return

    if run is None:
        log.info("no work")
        time.sleep(POLL_INTERVAL_SECONDS)
        return

    log.info("claimed run %s", run["id"])
    try:
        process_run(session, base_url, worker_id, run)
    except RunLostError as error:
        log.warning("%s; abandoning it", error)


def run_loop(session: requests.Session, base_url: str, worker_id: str) -> None:
    while True:
        poll_once(session, base_url, worker_id)


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Claim runs from the control plane and execute their stages."
    )
    parser.add_argument(
        "worker_id", help="this worker's id: letters, digits, and hyphens"
    )
    args = parser.parse_args()

    logging.basicConfig(
        level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s"
    )
    base_url = os.environ.get("CONTROL_PLANE_URL", DEFAULT_BASE_URL)
    session = requests.Session()

    log.info("worker %s starting against %s", args.worker_id, base_url)
    try:
        run_loop(session, base_url, args.worker_id)
    except KeyboardInterrupt:
        log.info("worker %s shutting down", args.worker_id)

    return 0


if __name__ == "__main__":
    sys.exit(main())
