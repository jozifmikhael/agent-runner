import pytest
import requests
import responses
from keys import API_KEY
from scripted import ScriptedModel

import worker
from llm import ModelCallError, ModelUnavailableError

RUN = {
    "id": "run-1",
    "task": "do it",
    "attempt": 1,
    "claimedAt": "2026-11-28T15:56:00Z",
    "leaseExpiresAt": "2026-11-28T15:56:30Z",
}


def _add_run_endpoints(base_url: str, worker_id: str) -> responses.BaseResponse:
    responses.add(
        responses.POST, f"{base_url}/api/v1/workers/{worker_id}/claims", json=RUN
    )
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/run-1/events",
        status=201,
    )
    return responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/run-1/completion",
        status=200,
    )


@responses.activate
def test_poll_once_backs_off_after_failing_a_run_on_an_overload(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    no_sleep: list[float],
) -> None:
    completion = _add_run_endpoints(base_url, worker_id)
    model = ScriptedModel(ModelCallError("OverloadedError", overloaded=True))

    worker.poll_once(session, base_url, worker_id, model, api_key=API_KEY)

    assert completion.call_count == 1
    assert no_sleep == [worker.MODEL_ERROR_BACKOFF_SECONDS]


@responses.activate
def test_poll_once_does_not_back_off_after_an_ordinary_model_error(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    no_sleep: list[float],
) -> None:
    completion = _add_run_endpoints(base_url, worker_id)
    model = ScriptedModel(ModelCallError("APIConnectionError"))

    worker.poll_once(session, base_url, worker_id, model, api_key=API_KEY)

    assert completion.call_count == 1
    assert no_sleep == []


@responses.activate
def test_poll_once_lets_a_fatal_model_error_escape_without_completing(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    completion = _add_run_endpoints(base_url, worker_id)
    model = ScriptedModel(ModelUnavailableError("AuthenticationError"))

    with pytest.raises(ModelUnavailableError):
        worker.poll_once(session, base_url, worker_id, model, api_key=API_KEY)

    assert completion.call_count == 0
