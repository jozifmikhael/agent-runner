import json

import requests
import responses

import control_plane

RUN_ID = "run-1"
ATTEMPT = 1


def _events_url(base_url: str, worker_id: str) -> str:
    return f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/events"


def _completion_url(base_url: str, worker_id: str) -> str:
    return f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/completion"


@responses.activate
def test_post_event_sends_kind_output_and_usage_in_the_wire_format(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(responses.POST, _events_url(base_url, worker_id), status=201)

    control_plane.post_event(
        session,
        base_url,
        worker_id,
        RUN_ID,
        ATTEMPT,
        "plan",
        "Completed plan",
        kind=control_plane.KIND_STAGE_COMPLETED,
        output="a\x00b",
        usage=control_plane.StageUsage("m", 1, 2, 3, 4),
    )

    assert json.loads(responses.calls[0].request.body) == {
        "attempt": ATTEMPT,
        "kind": "stage_completed",
        "stage": "plan",
        "message": "Completed plan",
        "output": "ab",
        "usage": {
            "model": "m",
            "inputTokens": 1,
            "outputTokens": 2,
            "cacheReadInputTokens": 3,
            "cacheCreationInputTokens": 4,
        },
    }


@responses.activate
def test_post_event_omits_output_and_usage_when_absent(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(responses.POST, _events_url(base_url, worker_id), status=201)

    control_plane.post_event(
        session, base_url, worker_id, RUN_ID, ATTEMPT, "plan", "Started plan"
    )

    body = json.loads(responses.calls[0].request.body)
    assert body["kind"] == "stage_started"
    assert "output" not in body
    assert "usage" not in body


@responses.activate
def test_complete_run_sends_result_and_message_and_cuts_the_result(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(responses.POST, _completion_url(base_url, worker_id), status=200)
    long_result = "x" * (control_plane.MAX_OUTPUT_LENGTH + 5)

    control_plane.complete_run(
        session, base_url, worker_id, RUN_ID, ATTEMPT, "failed", long_result, "why"
    )

    body = json.loads(responses.calls[0].request.body)
    assert body["message"] == "why"
    assert len(body["result"]) == control_plane.MAX_OUTPUT_LENGTH


@responses.activate
def test_complete_run_omits_result_and_message_when_absent(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(responses.POST, _completion_url(base_url, worker_id), status=200)

    control_plane.complete_run(session, base_url, worker_id, RUN_ID, ATTEMPT, "failed")

    assert json.loads(responses.calls[0].request.body) == {
        "attempt": ATTEMPT,
        "status": "failed",
    }


@responses.activate
def test_complete_run_sends_the_evaluation_in_the_wire_format(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(responses.POST, _completion_url(base_url, worker_id), status=200)

    control_plane.complete_run(
        session,
        base_url,
        worker_id,
        RUN_ID,
        ATTEMPT,
        "succeeded",
        evaluation=control_plane.Evaluation(False, 0.25, ("a", "b")),
    )

    body = json.loads(responses.calls[0].request.body)
    assert body["evaluation"] == {"passed": False, "score": 0.25, "reasons": ["a", "b"]}


@responses.activate
def test_complete_run_omits_evaluation_when_absent(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(responses.POST, _completion_url(base_url, worker_id), status=200)

    control_plane.complete_run(
        session, base_url, worker_id, RUN_ID, ATTEMPT, "succeeded"
    )

    assert "evaluation" not in json.loads(responses.calls[0].request.body)
