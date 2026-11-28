import json

import pytest
import requests
import responses

import worker

RUN_ID = "run-1"
ATTEMPT = 1


@responses.activate
def test_complete_run_raises_run_lost_error_on_409(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/completion",
        status=409,
    )

    with pytest.raises(worker.RunLostError):
        worker.complete_run(session, base_url, worker_id, RUN_ID, ATTEMPT, "succeeded")


@responses.activate
def test_complete_run_raises_http_error_on_400(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/completion",
        status=400,
    )

    with pytest.raises(requests.HTTPError):
        worker.complete_run(session, base_url, worker_id, RUN_ID, ATTEMPT, "succeeded")


@responses.activate
def test_complete_run_sends_attempt_in_body(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/completion",
        status=200,
    )

    worker.complete_run(session, base_url, worker_id, RUN_ID, ATTEMPT, "succeeded")

    assert json.loads(responses.calls[0].request.body)["attempt"] == ATTEMPT
