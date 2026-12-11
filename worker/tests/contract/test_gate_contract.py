from typing import Any

import pytest
import requests
from conftest import PASSING_EVALUATION, SUCCEEDED

import agent
import control_plane
from control_plane import Evaluation

FAILED = "failed"
AWAITING_APPROVAL = "awaiting_approval"
FAILING_EVALUATION = Evaluation(False, 0.2, ("not good enough",))
# 250 emoji are 500 UTF-16 code units, the control plane's limit per reason.
MAX_LENGTH_REASON = "\U0001f600" * 250


def _detail(session: requests.Session, base_url: str, run_id: str) -> dict[str, Any]:
    response = session.get(
        f"{base_url}/api/v1/runs/{run_id}",
        timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
    )
    response.raise_for_status()
    return response.json()


def test_failing_evaluation_leaves_the_run_awaiting_approval_with_its_evaluation(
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
        SUCCEEDED,
        "the result",
        evaluation=FAILING_EVALUATION,
    )

    detail = _detail(client_session, base_url, run_id)
    assert detail["status"] == AWAITING_APPROVAL
    assert detail["result"] == "the result"
    assert detail["evaluation"] == {
        "passed": False,
        "score": 0.2,
        "reasons": ["not good enough"],
    }


def test_passing_evaluation_succeeds(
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
        SUCCEEDED,
        "the result",
        evaluation=PASSING_EVALUATION,
    )

    detail = _detail(client_session, base_url, run_id)
    assert detail["status"] == SUCCEEDED
    assert detail["evaluation"]["passed"] is True


def test_worker_writes_to_a_held_run_raise_run_lost(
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
        SUCCEEDED,
        "the result",
        evaluation=FAILING_EVALUATION,
    )

    with pytest.raises(control_plane.RunLostError):
        control_plane.post_event(
            session, base_url, worker_id, run_id, attempt, "verify", "late"
        )
    with pytest.raises(control_plane.RunLostError):
        control_plane.send_heartbeat(session, base_url, worker_id, run_id, attempt)
    with pytest.raises(control_plane.RunLostError):
        control_plane.complete_run(
            session,
            base_url,
            worker_id,
            run_id,
            attempt,
            SUCCEEDED,
            evaluation=PASSING_EVALUATION,
        )


def test_ten_reasons_of_five_hundred_utf16_units_are_accepted(
    session: requests.Session,
    client_session: requests.Session,
    base_url: str,
    worker_id: str,
    claimed_run: dict[str, Any],
) -> None:
    run_id, attempt = claimed_run["id"], claimed_run["attempt"]
    reasons = (MAX_LENGTH_REASON,) * agent.MAX_REASONS

    control_plane.complete_run(
        session,
        base_url,
        worker_id,
        run_id,
        attempt,
        SUCCEEDED,
        evaluation=Evaluation(False, 0.0, reasons),
    )

    assert _detail(client_session, base_url, run_id)["evaluation"]["reasons"] == list(
        reasons
    )


def test_evaluation_on_a_failed_completion_is_rejected(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    claimed_run: dict[str, Any],
) -> None:
    run_id, attempt = claimed_run["id"], claimed_run["attempt"]

    with pytest.raises(requests.HTTPError) as rejected:
        control_plane.complete_run(
            session,
            base_url,
            worker_id,
            run_id,
            attempt,
            FAILED,
            evaluation=FAILING_EVALUATION,
        )

    assert rejected.value.response.status_code == 400
