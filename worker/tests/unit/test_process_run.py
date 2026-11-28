import json
import threading

import pytest
import requests
import responses

import worker

RUN = {"id": "run-1", "attempt": 1}


class _FakeHeartbeatThread:
    """Stands in for the real heartbeat thread so tests control `lost` directly.

    A real thread would race the stage loop, which `time.sleep` patched to a no-op
    makes near-instant; this fake makes loss detection deterministic, not
    timing-dependent.
    """

    def __init__(self) -> None:
        self.join_calls = 0

    def is_alive(self) -> bool:
        return self.join_calls == 0

    def join(self) -> None:
        self.join_calls += 1


def _patch_heartbeat(
    monkeypatch: pytest.MonkeyPatch, lost: threading.Event | None = None
) -> tuple[_FakeHeartbeatThread, threading.Event]:
    fake_thread = _FakeHeartbeatThread()
    stop = threading.Event()
    lost = lost if lost is not None else threading.Event()
    monkeypatch.setattr(
        worker,
        "start_heartbeat",
        lambda *args, **kwargs: worker.HeartbeatHandle(fake_thread, stop, lost),
    )
    return fake_thread, stop


@responses.activate
def test_process_run_posts_stages_in_order_then_completes_succeeded(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    fake_thread, stop = _patch_heartbeat(monkeypatch)
    for _ in worker.STAGES:
        responses.add(
            responses.POST,
            f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN['id']}/events",
            status=200,
        )
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN['id']}/completion",
        status=200,
    )

    worker.process_run(session, base_url, worker_id, RUN)

    event_calls = [call for call in responses.calls if "/events" in call.request.url]
    stages_posted = [json.loads(call.request.body)["stage"] for call in event_calls]
    assert stages_posted == list(worker.STAGES)
    assert all(
        json.loads(call.request.body)["attempt"] == RUN["attempt"]
        for call in event_calls
    )

    completion_call = responses.calls[-1]
    assert completion_call.request.url.endswith("/completion")
    completion_body = json.loads(completion_call.request.body)
    assert completion_body["status"] == "succeeded"
    assert completion_body["attempt"] == RUN["attempt"]

    # The heartbeat thread is stopped and joined on the normal exit path.
    assert stop.is_set()
    assert fake_thread.join_calls == 1


@responses.activate
def test_process_run_joins_heartbeat_thread_when_run_lost_mid_stage(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    fake_thread, stop = _patch_heartbeat(monkeypatch)
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN['id']}/events",
        status=409,
    )

    with pytest.raises(worker.RunLostError):
        worker.process_run(session, base_url, worker_id, RUN)

    assert stop.is_set()
    assert fake_thread.join_calls == 1


@responses.activate
def test_process_run_stops_before_next_stage_when_heartbeat_reports_loss(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    lost = threading.Event()

    def mark_lost_after_first_event(request: requests.PreparedRequest):
        lost.set()
        return (200, {}, "")

    responses.add_callback(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN['id']}/events",
        callback=mark_lost_after_first_event,
    )
    fake_thread, stop = _patch_heartbeat(monkeypatch, lost=lost)

    with pytest.raises(worker.RunLostError):
        worker.process_run(session, base_url, worker_id, RUN)

    event_calls = [call for call in responses.calls if "/events" in call.request.url]
    assert len(event_calls) == 1
    assert json.loads(event_calls[0].request.body)["stage"] == worker.STAGES[0]
    assert not any("/completion" in call.request.url for call in responses.calls)
    assert stop.is_set()
    assert fake_thread.join_calls == 1
