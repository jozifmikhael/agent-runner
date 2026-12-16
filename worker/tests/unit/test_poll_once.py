import pytest
import requests
import responses
from keys import API_KEY
from opentelemetry.trace import Tracer

import control_plane
import worker
from llm import ChatModel


@responses.activate
def test_poll_once_logs_warning_and_returns_on_connection_error(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    model: ChatModel,
    caplog: pytest.LogCaptureFixture,
    no_sleep: list[float],
    tracer: Tracer,
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        body=requests.ConnectionError("connection refused"),
    )

    with caplog.at_level("WARNING"):
        worker.poll_once(
            session, base_url, worker_id, model, api_key=API_KEY, tracer=tracer
        )

    assert "unreachable" in caplog.text
    assert no_sleep == [control_plane.POLL_INTERVAL_SECONDS]


@responses.activate
def test_poll_once_backs_off_on_read_timeout(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    model: ChatModel,
    no_sleep: list[float],
    tracer: Tracer,
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        body=requests.ReadTimeout("read timed out"),
    )

    worker.poll_once(
        session, base_url, worker_id, model, api_key=API_KEY, tracer=tracer
    )

    assert no_sleep == [control_plane.POLL_INTERVAL_SECONDS]


@responses.activate
def test_poll_once_sleeps_the_retry_after_on_no_work(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    model: ChatModel,
    no_sleep: list[float],
    tracer: Tracer,
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=204,
        headers={"Retry-After": "3"},
    )

    worker.poll_once(
        session, base_url, worker_id, model, api_key=API_KEY, tracer=tracer
    )

    assert no_sleep == [3]


@responses.activate
def test_poll_once_does_not_sleep_after_a_full_long_poll(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    model: ChatModel,
    no_sleep: list[float],
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    readings = iter((0.0, float(control_plane.CLAIM_WAIT_SECONDS)))
    monkeypatch.setattr("worker.time.monotonic", lambda: next(readings))
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=204,
    )

    worker.poll_once(
        session, base_url, worker_id, model, api_key=API_KEY, tracer=tracer
    )

    assert no_sleep == []


@responses.activate
def test_poll_once_abandons_run_on_run_lost_mid_run(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    model: ChatModel,
    caplog: pytest.LogCaptureFixture,
    tracer: Tracer,
) -> None:
    run = {
        "id": "run-1",
        "task": "do it",
        "attempt": 1,
        "claimedAt": "2026-11-28T15:56:00Z",
        "leaseExpiresAt": "2026-11-28T15:56:30Z",
    }
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        json=run,
        status=200,
    )
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{run['id']}/events",
        status=409,
    )

    with caplog.at_level("WARNING"):
        worker.poll_once(
            session, base_url, worker_id, model, api_key=API_KEY, tracer=tracer
        )

    assert "abandoning" in caplog.text
    # Only the claim and the 409'd event ran; a later completion call would be caught.
    assert len(responses.calls) == 2


@responses.activate
def test_poll_once_propagates_errors_other_than_run_lost(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    model: ChatModel,
    tracer: Tracer,
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        status=500,
    )

    with pytest.raises(requests.HTTPError):
        worker.poll_once(
            session, base_url, worker_id, model, api_key=API_KEY, tracer=tracer
        )
