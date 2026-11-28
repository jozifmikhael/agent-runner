"""Creates a worker to claim runs from the control plane."""

import argparse
import logging
import os
import sys
import threading
import time
from datetime import datetime
from typing import Any, NamedTuple

import requests

DEFAULT_BASE_URL = "http://127.0.0.1:8080"
REQUEST_TIMEOUT_SECONDS = 5
# Only the back-off after a connection error or a 204 that clearly did not wait.
POLL_INTERVAL_SECONDS = 2
CLAIM_WAIT_SECONDS = 20
MAX_RETRY_AFTER_SECONDS = 30
MAX_RETRY_AFTER_DIGITS = 9
# A 204 that returns faster than this was not a long poll: a control plane that predates
# `waitSeconds` ignores it and answers at once, which would otherwise be a tight loop.
MIN_LONG_POLL_SECONDS = CLAIM_WAIT_SECONDS // 2
STAGE_PAUSE_SECONDS = 3
STAGES = ("plan", "implement", "verify")

# A third of the control plane's default 30s lease (`agent-runner.lease.duration`), so a
# run survives two missed beats. The lease length itself is read from the claim.
HEARTBEAT_INTERVAL_SECONDS = 10

log = logging.getLogger(__name__)


class RunLostError(Exception):
    """Raised on 409: the control plane no longer counts this worker as the holder.

    Not retried, because the run is already finished or held by another worker; retrying
    cannot win it back.
    """


class HeartbeatHandle(NamedTuple):
    thread: threading.Thread
    stop: threading.Event
    lost: threading.Event


class ClaimResult(NamedTuple):
    run: dict[str, Any] | None
    retry_after: float


def claim_run(session: requests.Session, base_url: str, worker_id: str) -> ClaimResult:
    """Claim the next queued run, waiting server-side up to CLAIM_WAIT_SECONDS.

    `retry_after` is how long to sleep before claiming again; 0 after a full long poll,
    because the wait already happened on the control plane.
    """
    started = time.monotonic()
    response = session.post(
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        params={"waitSeconds": CLAIM_WAIT_SECONDS},
        # The read timeout must outlast the server's wait, or every idle poll times out.
        timeout=(REQUEST_TIMEOUT_SECONDS, CLAIM_WAIT_SECONDS + REQUEST_TIMEOUT_SECONDS),
    )
    if response.status_code == 204:
        return ClaimResult(None, _retry_delay(response, time.monotonic() - started))
    response.raise_for_status()
    return ClaimResult(response.json(), 0)


def _retry_delay(response: requests.Response, waited_seconds: float) -> float:
    parsed = _parse_retry_after(response.headers.get("Retry-After"))
    delay = 0 if parsed is None else min(parsed, MAX_RETRY_AFTER_SECONDS)
    if waited_seconds < MIN_LONG_POLL_SECONDS:
        return max(delay, POLL_INTERVAL_SECONDS)
    return delay


def _parse_retry_after(value: str | None) -> int | None:
    """Return whole seconds, or None for anything but a plain non-negative integer.

    The header is untrusted input. The HTTP-date form is deliberately treated as absent.
    """
    if value is None or len(value) > MAX_RETRY_AFTER_DIGITS:
        return None
    if not (value.isascii() and value.isdigit()):
        return None
    return int(value)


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
    lease_seconds: float,
    stop: threading.Event,
    lost: threading.Event,
) -> None:
    """Runs on its own thread with its own Session, since Session is not thread-safe.

    `stop.wait` doubles as the loop's sleep, so `stop_heartbeat` wakes it right away
    instead of waiting out the rest of the interval. A transport error or 5xx does not
    mean the lease is lost by itself, so the thread keeps beating; the lease is lost
    once a whole lease length passes with no successful renewal. That is measured from
    the last renewal (the claim, before the first), because the lease started then, on
    this worker's monotonic clock, so clock skew with the control plane cannot matter.
    Any other way out of the loop also sets `lost`: a thread that dies quietly would
    leave the run working with no lease behind it.
    """
    last_renewed = time.monotonic()
    try:
        with requests.Session() as session:
            while not stop.wait(HEARTBEAT_INTERVAL_SECONDS):
                try:
                    send_heartbeat(session, base_url, worker_id, run_id, attempt)
                    last_renewed = time.monotonic()
                except RunLostError as error:
                    log.warning("%s; heartbeat stopping", error)
                    lost.set()
                    return
                except requests.RequestException as error:
                    log.warning(
                        "run %s: heartbeat failed (%s)", run_id, type(error).__name__
                    )
                    if time.monotonic() - last_renewed >= lease_seconds:
                        log.warning("run %s: no renewal for a full lease", run_id)
                        lost.set()
                        return
    except BaseException:
        lost.set()
        raise


def start_heartbeat(
    base_url: str, worker_id: str, run_id: str, attempt: int, lease_seconds: float
) -> HeartbeatHandle:
    stop = threading.Event()
    lost = threading.Event()
    thread = threading.Thread(
        target=_heartbeat_until_stopped,
        args=(base_url, worker_id, run_id, attempt, lease_seconds, stop, lost),
        name=f"heartbeat-{run_id}",
        daemon=True,
    )
    thread.start()
    return HeartbeatHandle(thread, stop, lost)


def stop_heartbeat(heartbeat: HeartbeatHandle) -> None:
    heartbeat.stop.set()
    heartbeat.thread.join()


def lease_length_seconds(run: dict[str, Any]) -> float:
    claimed_at = datetime.fromisoformat(run["claimedAt"])
    lease_expires_at = datetime.fromisoformat(run["leaseExpiresAt"])
    return (lease_expires_at - claimed_at).total_seconds()


def process_run(
    session: requests.Session, base_url: str, worker_id: str, run: dict[str, Any]
) -> None:
    run_id = run["id"]
    attempt = run["attempt"]
    heartbeat = start_heartbeat(
        base_url, worker_id, run_id, attempt, lease_length_seconds(run)
    )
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
        claim = claim_run(session, base_url, worker_id)
    except (requests.ConnectionError, requests.Timeout):
        # Treated as an empty poll, so the worker survives a control plane restart.
        log.warning("control plane unreachable at %s", base_url)
        time.sleep(POLL_INTERVAL_SECONDS)
        return

    run = claim.run
    if run is None:
        log.info("no work")
        if claim.retry_after > 0:
            time.sleep(claim.retry_after)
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
