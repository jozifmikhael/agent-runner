import json

import pytest
import requests
import responses

import worker

RUN_ID = "run-1"
ATTEMPT = 1


@responses.activate
def test_post_event_raises_run_lost_error_on_409(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/events",
        status=409,
    )

    with pytest.raises(worker.RunLostError):
        worker.post_event(
            session, base_url, worker_id, RUN_ID, ATTEMPT, "plan", "Started plan"
        )


@responses.activate
def test_post_event_raises_http_error_on_400(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/events",
        status=400,
    )

    with pytest.raises(requests.HTTPError):
        worker.post_event(
            session, base_url, worker_id, RUN_ID, ATTEMPT, "plan", "Started plan"
        )


@responses.activate
def test_post_event_sends_attempt_in_body(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/events",
        status=200,
    )

    worker.post_event(
        session, base_url, worker_id, RUN_ID, ATTEMPT, "plan", "Started plan"
    )

    assert json.loads(responses.calls[0].request.body)["attempt"] == ATTEMPT
