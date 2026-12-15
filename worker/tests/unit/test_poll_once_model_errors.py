import json
from pathlib import Path

import pytest
import requests
import responses
from claude_fake import fake_model, records, result
from keys import API_KEY
from opentelemetry.trace import Tracer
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
    tracer: Tracer,
) -> None:
    completion = _add_run_endpoints(base_url, worker_id)
    model = ScriptedModel(ModelCallError("OverloadedError", overloaded=True))

    worker.poll_once(
        session, base_url, worker_id, model, api_key=API_KEY, tracer=tracer
    )

    assert completion.call_count == 1
    assert no_sleep == [worker.MODEL_ERROR_BACKOFF_SECONDS]


@responses.activate
def test_poll_once_does_not_back_off_after_an_ordinary_model_error(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    no_sleep: list[float],
    tracer: Tracer,
) -> None:
    completion = _add_run_endpoints(base_url, worker_id)
    model = ScriptedModel(ModelCallError("APIConnectionError"))

    worker.poll_once(
        session, base_url, worker_id, model, api_key=API_KEY, tracer=tracer
    )

    assert completion.call_count == 1
    assert no_sleep == []


@responses.activate
def test_poll_once_lets_a_fatal_model_error_escape_without_completing(
    session: requests.Session, base_url: str, worker_id: str, tracer: Tracer
) -> None:
    completion = _add_run_endpoints(base_url, worker_id)
    model = ScriptedModel(ModelUnavailableError("AuthenticationError"))

    with pytest.raises(ModelUnavailableError):
        worker.poll_once(
            session, base_url, worker_id, model, api_key=API_KEY, tracer=tracer
        )

    assert completion.call_count == 0


@responses.activate
def test_poll_once_completes_a_run_through_the_claude_code_backend(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    tmp_path: Path,
    tracer: Tracer,
) -> None:
    completion = _add_run_endpoints(base_url, worker_id)
    evaluation = {"passed": True, "score": 1, "reasons": ["ok"]}
    model = fake_model(tmp_path, result(result="Paris", structured_output=evaluation))

    worker.poll_once(
        session, base_url, worker_id, model, api_key=API_KEY, tracer=tracer
    )

    body = json.loads(completion.calls[0].request.body)
    assert body["status"] == "succeeded"
    assert body["result"] == "Paris"
    assert body["evaluation"] == {"passed": True, "score": 1.0, "reasons": ["ok"]}
    calls = records(tmp_path)
    assert [call["argv"][call["argv"].index("--effort") + 1] for call in calls] == [
        "medium",
        "high",
        "medium",
    ]
    assert ["--json-schema" in call["argv"] for call in calls] == [False, False, True]


@responses.activate
def test_poll_once_fails_the_run_on_a_claude_code_run_error(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    tmp_path: Path,
    no_sleep: list[float],
    tracer: Tracer,
) -> None:
    completion = _add_run_endpoints(base_url, worker_id)
    model = fake_model(tmp_path, result(is_error=True), exit_code=1)

    worker.poll_once(
        session, base_url, worker_id, model, api_key=API_KEY, tracer=tracer
    )

    assert completion.call_count == 1
    body = json.loads(completion.calls[0].request.body)
    assert body["status"] == "failed"
    assert body["message"] == "ClaudeCodeRunError"
    assert worker.MODEL_ERROR_BACKOFF_SECONDS not in no_sleep


@responses.activate
def test_poll_once_leaves_the_run_to_its_lease_when_the_usage_limit_is_hit(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    tmp_path: Path,
    tracer: Tracer,
) -> None:
    completion = _add_run_endpoints(base_url, worker_id)
    stdout = result(is_error=True, subtype="error_during_execution")
    stdout["api_error_status"] = 429
    model = fake_model(tmp_path, stdout, exit_code=1)

    with pytest.raises(ModelUnavailableError):
        worker.poll_once(
            session, base_url, worker_id, model, api_key=API_KEY, tracer=tracer
        )

    assert completion.call_count == 0
