from typing import Any

import requests

import control_plane

USAGE = control_plane.StageUsage("fake", 11, 22, 33, 44)
OUTPUT = "1. plan \U0001f600"


def _detail(session: requests.Session, base_url: str, run_id: str) -> dict[str, Any]:
    response = session.get(
        f"{base_url}/api/v1/runs/{run_id}",
        timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
    )
    response.raise_for_status()
    return response.json()


def test_stage_completed_event_with_output_and_usage_appears_on_run_detail(
    session: requests.Session,
    client_session: requests.Session,
    base_url: str,
    worker_id: str,
    claimed_run: dict[str, Any],
) -> None:
    run_id, attempt = claimed_run["id"], claimed_run["attempt"]

    control_plane.post_event(
        session,
        base_url,
        worker_id,
        run_id,
        attempt,
        "plan",
        "Completed plan",
        kind=control_plane.KIND_STAGE_COMPLETED,
        output=OUTPUT,
        usage=USAGE,
    )

    events = _detail(client_session, base_url, run_id)["events"]
    completed = [e for e in events if e["kind"] == "stage_completed"]
    assert len(completed) == 1
    assert completed[0]["output"] == OUTPUT
    assert completed[0]["usage"]["model"] == "fake"
    assert completed[0]["usage"]["outputTokens"] == USAGE.output_tokens
    assert completed[0]["usage"]["cacheCreationInputTokens"] == 44


def test_completion_with_result_and_message_shows_on_run_detail(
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
        "failed",
        result=OUTPUT,
        message="output truncated",
    )

    detail = _detail(client_session, base_url, run_id)
    assert detail["status"] == "failed"
    assert detail["result"] == OUTPUT
    completed = [e for e in detail["events"] if e["kind"] == "completed"]
    assert completed[0]["message"] == "output truncated"
