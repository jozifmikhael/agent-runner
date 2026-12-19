import os
from typing import Any

import pytest
import requests
from conftest import PASSING_EVALUATION, SUCCEEDED
from opentelemetry.sdk.trace import TracerProvider

import control_plane
import llm
import worker

STALE_ATTEMPT_OFFSET = 1


def test_claim_returns_the_submitted_run(claimed_run: dict[str, Any]) -> None:
    assert claimed_run["attempt"] >= 1
    assert worker.lease_length_seconds(claimed_run) > 0


def test_processed_run_events_carry_attempt_and_worker(
    session: requests.Session,
    client_session: requests.Session,
    base_url: str,
    worker_id: str,
    claimed_run: dict[str, Any],
) -> None:
    worker.process_run(
        session,
        base_url,
        worker_id,
        claimed_run,
        llm.FakeModel(),
        api_key=os.environ["AGENT_RUNNER_API_KEY"],
        tracer=TracerProvider().get_tracer("contract"),
    )

    response = client_session.get(
        f"{base_url}/api/v1/runs/{claimed_run['id']}",
        timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
    )
    response.raise_for_status()
    events = response.json()["events"]

    attempt = claimed_run["attempt"]
    stages = ("plan", "implement", "verify")
    expected_kinds = [
        kind for _ in stages for kind in ("stage_started", "stage_completed")
    ] + ["completed"]
    assert [(e["kind"], e["attempt"], e["workerId"]) for e in events] == [
        (kind, attempt, worker_id) for kind in expected_kinds
    ]


def test_event_heartbeat_and_completion_succeed_with_claimed_attempt(
    session: requests.Session,
    client_session: requests.Session,
    base_url: str,
    worker_id: str,
    claimed_run: dict[str, Any],
) -> None:
    run_id, attempt = claimed_run["id"], claimed_run["attempt"]

    control_plane.post_event(
        session, base_url, worker_id, run_id, attempt, "plan", "hello"
    )
    control_plane.send_heartbeat(session, base_url, worker_id, run_id, attempt)
    control_plane.complete_run(
        session,
        base_url,
        worker_id,
        run_id,
        attempt,
        "succeeded",
        evaluation=PASSING_EVALUATION,
    )

    detail = client_session.get(
        f"{base_url}/api/v1/runs/{run_id}",
        timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
    ).json()
    assert detail["status"] == "succeeded"


def test_stale_attempt_raises_run_lost(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    claimed_run: dict[str, Any],
) -> None:
    run_id = claimed_run["id"]
    stale = claimed_run["attempt"] + STALE_ATTEMPT_OFFSET

    with pytest.raises(control_plane.RunLostError):
        control_plane.post_event(
            session, base_url, worker_id, run_id, stale, "plan", "x"
        )
    with pytest.raises(control_plane.RunLostError):
        control_plane.send_heartbeat(session, base_url, worker_id, run_id, stale)
    with pytest.raises(control_plane.RunLostError):
        control_plane.complete_run(
            session,
            base_url,
            worker_id,
            run_id,
            stale,
            "succeeded",
            evaluation=PASSING_EVALUATION,
        )


def test_completing_twice_raises_run_lost(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    claimed_run: dict[str, Any],
) -> None:
    run_id, attempt = claimed_run["id"], claimed_run["attempt"]
    control_plane.complete_run(
        session,
        base_url,
        worker_id,
        run_id,
        attempt,
        "succeeded",
        evaluation=PASSING_EVALUATION,
    )

    with pytest.raises(control_plane.RunLostError):
        control_plane.complete_run(
            session,
            base_url,
            worker_id,
            run_id,
            attempt,
            "succeeded",
            evaluation=PASSING_EVALUATION,
        )


def test_succeeded_completion_with_an_evaluation_is_accepted(
    session: requests.Session,
    client_session: requests.Session,
    base_url: str,
    worker_id: str,
    claimed_run: dict[str, Any],
) -> None:
    run_id, attempt = claimed_run["id"], claimed_run["attempt"]

    control_plane.complete_run(
        session,
        base_url,
        worker_id,
        run_id,
        attempt,
        "succeeded",
        evaluation=PASSING_EVALUATION,
    )

    detail = client_session.get(
        f"{base_url}/api/v1/runs/{run_id}",
        timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
    ).json()
    assert detail["status"] == "succeeded"


def test_worker_is_listed_busy_while_processing(
    session: requests.Session,
    client_session: requests.Session,
    base_url: str,
    worker_id: str,
    claimed_run: dict[str, Any],
) -> None:
    try:
        response = client_session.get(
            f"{base_url}/api/v1/runs/workers",
            timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
        )
        listed = {entry["workerId"]: entry for entry in response.json()["workers"]}
    finally:
        control_plane.complete_run(
            session,
            base_url,
            worker_id,
            claimed_run["id"],
            claimed_run["attempt"],
            SUCCEEDED,
            evaluation=PASSING_EVALUATION,
        )

    assert response.status_code == 200
    assert listed[worker_id]["state"] == "busy"
    assert listed[worker_id]["currentRunId"] == claimed_run["id"]
