"""What a failed control plane request does to the claim, the run and the worker."""

import logging
import threading
from typing import Any

import pytest
import requests
import responses
from keys import API_KEY
from opentelemetry.trace import Tracer
from scripted import GOOD_VERDICT, ScriptedModel, reply

import worker

RUN = {
    "id": "run-1",
    "task": "write a haiku",
    "attempt": 1,
    "claimedAt": "2026-11-28T15:56:00Z",
    "leaseExpiresAt": "2026-11-28T15:56:30Z",
}
SECRET = "task text in an error body"
CONNECTION_ERROR = requests.ConnectionError("refused")
READ_TIMEOUT = requests.ReadTimeout("slow")


class _Lease(threading.Event):
    """A `lost` event that records each wait and never sleeps."""

    def __init__(self, lost_on_wait: int | None = None) -> None:
        super().__init__()
        self.waits: list[float | None] = []
        self._lost_on_wait = lost_on_wait

    def wait(self, timeout: float | None = None) -> bool:
        self.waits.append(timeout)
        if len(self.waits) == self._lost_on_wait:
            self.set()
        return self.is_set()


class _Thread:
    joined = False

    def join(self) -> None:
        self.joined = True


@pytest.fixture
def lease() -> _Lease:
    return _Lease()


@pytest.fixture
def heartbeat(monkeypatch: pytest.MonkeyPatch, lease: _Lease) -> worker.HeartbeatHandle:
    handle = worker.HeartbeatHandle(_Thread(), threading.Event(), lease)  # type: ignore[arg-type]
    monkeypatch.setattr("worker.start_heartbeat", lambda *_, **__: handle)
    return handle


def _model() -> ScriptedModel:
    return ScriptedModel(reply("1. plan"), reply("the poem"), reply(GOOD_VERDICT))


def _answer(url: str, answer: int | Exception) -> responses.BaseResponse:
    if isinstance(answer, Exception):
        return responses.add(responses.POST, url, body=answer)
    return responses.add(responses.POST, url, status=answer, body=SECRET)


def _claims_url(base_url: str, worker_id: str) -> str:
    return f"{base_url}/api/v1/workers/{worker_id}/claims"


def _run_url(base_url: str, worker_id: str, endpoint: str) -> str:
    return f"{base_url}/api/v1/workers/{worker_id}/runs/run-1/{endpoint}"


def _add_run(base_url: str, worker_id: str) -> None:
    responses.add(responses.POST, _claims_url(base_url, worker_id), json=RUN)


@pytest.mark.parametrize(
    "answer",
    [
        {"status": 500},
        {"status": 503},
        {"status": 429},
        {"status": 200, "body": "<html>"},
        {"body": requests.exceptions.ChunkedEncodingError("cut short")},
        {"body": requests.exceptions.ContentDecodingError("bad gzip")},
    ],
    ids=["500", "503", "429", "not-json", "cut-short", "bad-encoding"],
)
@responses.activate
def test_claim_error_that_may_pass_is_an_empty_poll(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    no_sleep: list[float],
    tracer: Tracer,
    answer: dict[str, Any],
) -> None:
    responses.add(responses.POST, _claims_url(base_url, worker_id), **answer)

    worker.poll_once(
        session, base_url, worker_id, _model(), api_key=API_KEY, tracer=tracer
    )

    assert no_sleep == [worker.CLAIM_ERROR_BACKOFF_SECONDS]


@responses.activate
def test_a_claim_answered_with_null_waits_before_the_next(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    no_sleep: list[float],
    tracer: Tracer,
) -> None:
    responses.add(responses.POST, _claims_url(base_url, worker_id), body="null")

    worker.poll_once(
        session, base_url, worker_id, _model(), api_key=API_KEY, tracer=tracer
    )

    assert no_sleep == [worker.POLL_INTERVAL_SECONDS]


@pytest.mark.parametrize("status", [400, 404])
@responses.activate
def test_claim_error_that_will_repeat_propagates(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    tracer: Tracer,
    status: int,
) -> None:
    responses.add(responses.POST, _claims_url(base_url, worker_id), status=status)

    with pytest.raises(requests.HTTPError):
        worker.poll_once(
            session, base_url, worker_id, _model(), api_key=API_KEY, tracer=tracer
        )


def test_claim_to_an_unusable_url_propagates(
    session: requests.Session, worker_id: str, tracer: Tracer
) -> None:
    with pytest.raises(requests.exceptions.MissingSchema):
        worker.poll_once(
            session,
            "control-plane",
            worker_id,
            _model(),
            api_key=API_KEY,
            tracer=tracer,
        )


@pytest.mark.parametrize(
    "answer",
    [400, 503, CONNECTION_ERROR, READ_TIMEOUT],
    ids=["400", "503", "connection-error", "read-timeout"],
)
@responses.activate
def test_an_event_error_leaves_the_run_to_its_lease(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    no_sleep: list[float],
    tracer: Tracer,
    heartbeat: worker.HeartbeatHandle,
    answer: int | Exception,
) -> None:
    _add_run(base_url, worker_id)
    event = _answer(_run_url(base_url, worker_id, "events"), answer)
    completion = _answer(_run_url(base_url, worker_id, "completion"), 200)

    worker.poll_once(
        session, base_url, worker_id, _model(), api_key=API_KEY, tracer=tracer
    )

    assert (event.call_count, completion.call_count) == (1, 0)
    assert heartbeat.stop.is_set()
    assert no_sleep == [worker.RUN_ERROR_BACKOFF_SECONDS]


@responses.activate
def test_an_error_log_has_no_url_or_body(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    tracer: Tracer,
    heartbeat: worker.HeartbeatHandle,
    caplog: pytest.LogCaptureFixture,
) -> None:
    _add_run(base_url, worker_id)
    _answer(_run_url(base_url, worker_id, "events"), 201)
    _answer(_run_url(base_url, worker_id, "completion"), 503)

    with caplog.at_level(logging.WARNING):
        worker.poll_once(
            session, base_url, worker_id, _model(), api_key=API_KEY, tracer=tracer
        )

    assert "run run-1: completion failed (HTTPError 503)" in caplog.text
    assert "control plane error (HTTPError 503); leaving it to its lease" in caplog.text
    assert base_url not in caplog.text
    assert SECRET not in caplog.text


@pytest.mark.parametrize(
    "answer",
    [503, 429, CONNECTION_ERROR, READ_TIMEOUT],
    ids=["503", "429", "connection-error", "read-timeout"],
)
@responses.activate
def test_completion_is_retried_until_it_is_stored(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    no_sleep: list[float],
    tracer: Tracer,
    heartbeat: worker.HeartbeatHandle,
    lease: _Lease,
    answer: int | Exception,
) -> None:
    _add_run(base_url, worker_id)
    _answer(_run_url(base_url, worker_id, "events"), 201)
    url = _run_url(base_url, worker_id, "completion")
    failed = [_answer(url, answer), _answer(url, answer)]
    stored = _answer(url, 200)

    worker.poll_once(
        session, base_url, worker_id, _model(), api_key=API_KEY, tracer=tracer
    )

    assert [call.call_count for call in (*failed, stored)] == [1, 1, 1]
    bodies = {call.request.body for call in responses.calls if call.request.url == url}
    assert len(bodies) == 1
    assert lease.waits == [1, 2]
    assert no_sleep == []


@responses.activate
def test_completion_retry_that_finds_the_run_finished_ends_it(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    no_sleep: list[float],
    tracer: Tracer,
    heartbeat: worker.HeartbeatHandle,
) -> None:
    _add_run(base_url, worker_id)
    _answer(_run_url(base_url, worker_id, "events"), 201)
    url = _run_url(base_url, worker_id, "completion")
    _answer(url, READ_TIMEOUT)
    refused = _answer(url, 409)

    worker.poll_once(
        session, base_url, worker_id, _model(), api_key=API_KEY, tracer=tracer
    )

    assert refused.call_count == 1
    assert no_sleep == []


@responses.activate
def test_completion_retry_stops_when_the_lease_is_lost(
    monkeypatch: pytest.MonkeyPatch,
    session: requests.Session,
    base_url: str,
    worker_id: str,
    tracer: Tracer,
) -> None:
    handle = worker.HeartbeatHandle(_Thread(), threading.Event(), _Lease(2))  # type: ignore[arg-type]
    monkeypatch.setattr("worker.start_heartbeat", lambda *_, **__: handle)
    _add_run(base_url, worker_id)
    _answer(_run_url(base_url, worker_id, "events"), 201)
    completion = _answer(_run_url(base_url, worker_id, "completion"), 503)

    worker.poll_once(
        session, base_url, worker_id, _model(), api_key=API_KEY, tracer=tracer
    )

    assert completion.call_count == 2


@responses.activate
def test_completion_is_not_retried_after_a_refusal(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    no_sleep: list[float],
    tracer: Tracer,
    heartbeat: worker.HeartbeatHandle,
) -> None:
    _add_run(base_url, worker_id)
    _answer(_run_url(base_url, worker_id, "events"), 201)
    completion = _answer(_run_url(base_url, worker_id, "completion"), 400)

    worker.poll_once(
        session, base_url, worker_id, _model(), api_key=API_KEY, tracer=tracer
    )

    assert completion.call_count == 1
    assert no_sleep == [worker.RUN_ERROR_BACKOFF_SECONDS]


@responses.activate
def test_completion_gives_up_after_the_last_delay(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    no_sleep: list[float],
    tracer: Tracer,
    heartbeat: worker.HeartbeatHandle,
    lease: _Lease,
) -> None:
    _add_run(base_url, worker_id)
    _answer(_run_url(base_url, worker_id, "events"), 201)
    completion = _answer(_run_url(base_url, worker_id, "completion"), 503)

    worker.poll_once(
        session, base_url, worker_id, _model(), api_key=API_KEY, tracer=tracer
    )

    assert completion.call_count == len(worker.COMPLETION_RETRY_DELAYS_SECONDS) + 1
    assert lease.waits == list(worker.COMPLETION_RETRY_DELAYS_SECONDS)
    assert heartbeat.stop.is_set()
    assert no_sleep == [worker.RUN_ERROR_BACKOFF_SECONDS]


@responses.activate
def test_ctrl_c_during_a_completion_retry_stops_the_worker(
    monkeypatch: pytest.MonkeyPatch,
    session: requests.Session,
    base_url: str,
    worker_id: str,
    tracer: Tracer,
    heartbeat: worker.HeartbeatHandle,
) -> None:
    def interrupt(_: float) -> bool:
        raise KeyboardInterrupt

    monkeypatch.setattr(heartbeat.lost, "wait", interrupt)
    _add_run(base_url, worker_id)
    _answer(_run_url(base_url, worker_id, "events"), 201)
    _answer(_run_url(base_url, worker_id, "completion"), 503)

    with pytest.raises(KeyboardInterrupt):
        worker.poll_once(
            session, base_url, worker_id, _model(), api_key=API_KEY, tracer=tracer
        )

    assert heartbeat.stop.is_set()
