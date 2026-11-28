import json
import threading

import pytest
import requests
import responses

import worker

RUN_ID = "run-1"
ATTEMPT = 1


@responses.activate
def test_send_heartbeat_sends_attempt_and_succeeds_on_200(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/heartbeat",
        json={"leaseExpiresAt": "2026-01-01T00:00:30Z"},
        status=200,
    )

    worker.send_heartbeat(session, base_url, worker_id, RUN_ID, ATTEMPT)

    assert json.loads(responses.calls[0].request.body)["attempt"] == ATTEMPT


@responses.activate
def test_send_heartbeat_raises_run_lost_error_on_409(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/heartbeat",
        status=409,
    )

    with pytest.raises(worker.RunLostError):
        worker.send_heartbeat(session, base_url, worker_id, RUN_ID, ATTEMPT)


@responses.activate
def test_send_heartbeat_raises_http_error_on_404(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/heartbeat",
        status=404,
    )

    with pytest.raises(requests.HTTPError):
        worker.send_heartbeat(session, base_url, worker_id, RUN_ID, ATTEMPT)


@responses.activate
def test_heartbeat_thread_sends_while_running_and_stops_on_join(
    base_url: str, worker_id: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(worker, "HEARTBEAT_INTERVAL_SECONDS", 0.01)
    sent = threading.Event()

    def record_and_ok(request: requests.PreparedRequest):
        sent.set()
        return (200, {}, json.dumps({"leaseExpiresAt": "2026-01-01T00:00:30Z"}))

    responses.add_callback(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/heartbeat",
        callback=record_and_ok,
    )

    handle = worker.start_heartbeat(base_url, worker_id, RUN_ID, ATTEMPT)
    heartbeat_sent = sent.wait(timeout=2)
    worker.stop_heartbeat(handle)

    assert heartbeat_sent
    assert not handle.thread.is_alive()
    assert not handle.lost.is_set()


@responses.activate
def test_heartbeat_thread_sets_lost_on_409(
    base_url: str, worker_id: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(worker, "HEARTBEAT_INTERVAL_SECONDS", 0.01)
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/heartbeat",
        status=409,
    )

    handle = worker.start_heartbeat(base_url, worker_id, RUN_ID, ATTEMPT)
    lost_detected = handle.lost.wait(timeout=2)
    worker.stop_heartbeat(handle)

    assert lost_detected
    assert not handle.thread.is_alive()


@responses.activate
def test_heartbeat_thread_sets_lost_once_connection_errors_outlast_the_lease(
    base_url: str, worker_id: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(worker, "HEARTBEAT_INTERVAL_SECONDS", 0.01)
    monkeypatch.setattr(worker, "LEASE_DURATION_SECONDS", 0)
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/heartbeat",
        body=requests.ConnectionError("connection refused"),
    )

    handle = worker.start_heartbeat(base_url, worker_id, RUN_ID, ATTEMPT)
    lost_detected = handle.lost.wait(timeout=2)
    worker.stop_heartbeat(handle)

    assert lost_detected
    assert not handle.thread.is_alive()


@responses.activate
def test_heartbeat_thread_tolerates_a_connection_error_shorter_than_the_lease(
    base_url: str, worker_id: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(worker, "HEARTBEAT_INTERVAL_SECONDS", 0.01)
    monkeypatch.setattr(worker, "LEASE_DURATION_SECONDS", 60)
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/heartbeat",
        body=requests.ConnectionError("connection refused"),
    )

    handle = worker.start_heartbeat(base_url, worker_id, RUN_ID, ATTEMPT)
    # A short, deterministic window: long enough for several failed attempts,
    # short enough to stay well under the patched 60s lease.
    lost_detected = handle.lost.wait(timeout=0.2)
    worker.stop_heartbeat(handle)

    assert not lost_detected
    assert not handle.thread.is_alive()
