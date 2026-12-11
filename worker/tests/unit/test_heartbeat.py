import json
import threading
from types import SimpleNamespace

import pytest
import requests
import responses
from keys import API_KEY

import control_plane
import worker

RUN_ID = "run-1"
ATTEMPT = 1
LEASE_SECONDS = 30
HEARTBEAT_STEP = 10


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

    control_plane.send_heartbeat(session, base_url, worker_id, RUN_ID, ATTEMPT)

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

    with pytest.raises(control_plane.RunLostError):
        control_plane.send_heartbeat(session, base_url, worker_id, RUN_ID, ATTEMPT)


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
        control_plane.send_heartbeat(session, base_url, worker_id, RUN_ID, ATTEMPT)


class _FakeClock:
    """Advances only when the fake control plane is called, so lease maths is exact."""

    def __init__(self) -> None:
        self.now = 0.0

    def monotonic(self) -> float:
        return self.now

    def tick(self, seconds: float) -> None:
        self.now += seconds


def _use_fake_clock(monkeypatch: pytest.MonkeyPatch) -> _FakeClock:
    clock = _FakeClock()
    # Replace only worker's reference, so threading and responses keep the real clock.
    monkeypatch.setattr(
        worker, "time", SimpleNamespace(monotonic=clock.monotonic, sleep=lambda _: None)
    )
    monkeypatch.setattr(worker, "HEARTBEAT_INTERVAL_SECONDS", 0.001)
    return clock


def _scripted_heartbeats(
    base_url: str, worker_id: str, clock: _FakeClock, outcomes: list[object]
) -> tuple[list[int], threading.Event]:
    """Each call advances the clock one heartbeat interval, then plays the next outcome.

    An outcome is an HTTP status, or an exception to raise; the last one repeats. The
    returned event is set once every scripted outcome has been played.
    """
    calls: list[int] = []
    all_played = threading.Event()

    def respond(request: requests.PreparedRequest):
        clock.tick(HEARTBEAT_STEP)
        calls.append(len(calls) + 1)
        outcome = outcomes[min(len(calls), len(outcomes)) - 1]
        if len(calls) >= len(outcomes):
            all_played.set()
        if isinstance(outcome, Exception):
            raise outcome
        return (outcome, {}, json.dumps({"leaseExpiresAt": "2026-01-01T00:00:30Z"}))

    responses.add_callback(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/heartbeat",
        callback=respond,
    )
    return calls, all_played


def _start(base_url: str, worker_id: str) -> worker.HeartbeatHandle:
    return worker.start_heartbeat(
        base_url, worker_id, RUN_ID, ATTEMPT, LEASE_SECONDS, api_key=API_KEY
    )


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

    handle = _start(base_url, worker_id)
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

    handle = _start(base_url, worker_id)
    lost_detected = handle.lost.wait(timeout=2)
    worker.stop_heartbeat(handle)

    assert lost_detected
    assert not handle.thread.is_alive()


@pytest.mark.parametrize(
    "failure",
    [
        requests.ConnectionError("connection refused"),
        requests.ReadTimeout("read timed out"),
        500,
    ],
    ids=["connection-error", "read-timeout", "http-500"],
)
@responses.activate
def test_heartbeat_thread_sets_lost_once_failures_outlast_the_lease(
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    failure: object,
) -> None:
    clock = _use_fake_clock(monkeypatch)
    calls, _ = _scripted_heartbeats(base_url, worker_id, clock, [failure])

    handle = _start(base_url, worker_id)
    lost_detected = handle.lost.wait(timeout=2)
    worker.stop_heartbeat(handle)

    assert lost_detected
    # Beats at 10 s and 20 s fail inside the 30 s lease; the one at 30 s exhausts it.
    assert len(calls) == LEASE_SECONDS // HEARTBEAT_STEP


@responses.activate
def test_heartbeat_thread_measures_the_outage_from_the_last_renewal(
    base_url: str, worker_id: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    clock = _use_fake_clock(monkeypatch)
    ok, down = 200, requests.ConnectionError("connection refused")
    calls, _ = _scripted_heartbeats(base_url, worker_id, clock, [ok, down])

    handle = _start(base_url, worker_id)
    lost_detected = handle.lost.wait(timeout=2)
    worker.stop_heartbeat(handle)

    assert lost_detected
    # Renewed at 10 s, so the lease ran out at 40 s: the fourth beat. Counting from
    # the first failure (20 s) would only have noticed at the fifth.
    assert len(calls) == 1 + LEASE_SECONDS // HEARTBEAT_STEP


@responses.activate
def test_heartbeat_thread_survives_failures_shorter_than_the_lease(
    base_url: str, worker_id: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    clock = _use_fake_clock(monkeypatch)
    down = requests.ReadTimeout("read timed out")
    ok = 200
    calls, all_played = _scripted_heartbeats(
        base_url, worker_id, clock, [down, down, ok, ok, ok]
    )

    handle = _start(base_url, worker_id)
    # The wait proves the thread kept beating through the failures before we assert.
    beat_through_failures = all_played.wait(timeout=2)
    worker.stop_heartbeat(handle)

    assert beat_through_failures
    assert not handle.lost.is_set()


@pytest.mark.filterwarnings("ignore::pytest.PytestUnhandledThreadExceptionWarning")
def test_heartbeat_thread_sets_lost_on_any_unexpected_exit(
    base_url: str, worker_id: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(worker, "HEARTBEAT_INTERVAL_SECONDS", 0.001)

    def explode(*args: object) -> None:
        raise ValueError("unexpected")

    monkeypatch.setattr(worker, "send_heartbeat", explode)

    handle = _start(base_url, worker_id)
    lost_detected = handle.lost.wait(timeout=2)
    worker.stop_heartbeat(handle)

    assert lost_detected


@responses.activate
def test_send_heartbeat_raises_auth_error_on_401(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/heartbeat",
        status=401,
    )

    with pytest.raises(control_plane.ControlPlaneAuthError) as raised:
        control_plane.send_heartbeat(session, base_url, worker_id, RUN_ID, ATTEMPT)

    assert raised.value.status == 401


@responses.activate
def test_heartbeat_thread_sets_lost_on_auth_error(
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
) -> None:
    monkeypatch.setattr(worker, "HEARTBEAT_INTERVAL_SECONDS", 0.01)
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/heartbeat",
        status=403,
    )

    handle = _start(base_url, worker_id)
    lost_detected = handle.lost.wait(timeout=2)
    handle.thread.join(timeout=2)
    still_alive = handle.thread.is_alive()
    worker.stop_heartbeat(handle)

    assert lost_detected
    assert not still_alive
    assert (
        f"control plane refused worker {worker_id}'s API key (403); heartbeat stopping"
        in caplog.text
    )


@responses.activate
def test_heartbeat_session_carries_the_api_key(
    base_url: str, worker_id: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(worker, "HEARTBEAT_INTERVAL_SECONDS", 0.01)
    sent = threading.Event()

    def record(request: requests.PreparedRequest) -> tuple[int, dict[str, str], str]:
        sent.set()
        return (200, {}, json.dumps({"leaseExpiresAt": "2026-01-01T00:00:30Z"}))

    responses.add_callback(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN_ID}/heartbeat",
        callback=record,
    )

    handle = _start(base_url, worker_id)
    heartbeat_sent = sent.wait(timeout=2)
    worker.stop_heartbeat(handle)

    assert heartbeat_sent
    assert responses.calls[0].request.headers["Authorization"] == f"Bearer {API_KEY}"
