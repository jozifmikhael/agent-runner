from pathlib import Path

import pytest
import requests
import responses
from keys import API_KEY
from opentelemetry.trace import Tracer

import control_plane
import worker
from llm import ChatModel

RUN_ID = "run-1"
ATTEMPT = 1
RUN = {
    "id": RUN_ID,
    "task": "do it",
    "attempt": ATTEMPT,
    "claimedAt": "2026-11-28T15:56:00Z",
    "leaseExpiresAt": "2026-11-28T15:56:30Z",
}


def _worker_url(base_url: str, worker_id: str, path: str) -> str:
    return f"{base_url}/api/v1/workers/{worker_id}/{path}"


@responses.activate
def test_new_session_sends_bearer_header(base_url: str, worker_id: str) -> None:
    responses.add(
        responses.POST, _worker_url(base_url, worker_id, "claims"), status=204
    )
    session = control_plane.new_session(API_KEY)

    control_plane.claim_run(session, base_url, worker_id)

    assert (
        responses.calls[0].request.headers["Authorization"]
        == "Bearer ar_test-worker-1-key-not-a-secret0000000000000"
    )


@responses.activate
def test_new_session_header_survives_a_netrc_entry(
    base_url: str,
    worker_id: str,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    netrc = tmp_path / "netrc"
    netrc.write_text("machine control-plane.test login someone password else\n")
    monkeypatch.setenv("NETRC", str(netrc))
    responses.add(
        responses.POST, _worker_url(base_url, worker_id, "claims"), status=204
    )

    control_plane.claim_run(control_plane.new_session(API_KEY), base_url, worker_id)

    assert responses.calls[0].request.headers["Authorization"] == f"Bearer {API_KEY}"


@responses.activate
@pytest.mark.parametrize("status", [401, 403])
def test_claim_raises_auth_error_on_refusal(
    session: requests.Session, base_url: str, worker_id: str, status: int
) -> None:
    responses.add(
        responses.POST, _worker_url(base_url, worker_id, "claims"), status=status
    )

    with pytest.raises(control_plane.ControlPlaneAuthError) as raised:
        control_plane.claim_run(session, base_url, worker_id)

    assert raised.value.status == status
    assert str(raised.value) == (
        f"control plane refused worker {worker_id}'s API key ({status})"
    )


@responses.activate
def test_post_event_raises_auth_error_on_401(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        _worker_url(base_url, worker_id, f"runs/{RUN_ID}/events"),
        status=401,
    )

    with pytest.raises(control_plane.ControlPlaneAuthError):
        control_plane.post_event(
            session, base_url, worker_id, RUN_ID, ATTEMPT, "plan", "Started plan"
        )


@responses.activate
def test_complete_run_raises_auth_error_on_403(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        _worker_url(base_url, worker_id, f"runs/{RUN_ID}/completion"),
        status=403,
    )

    with pytest.raises(control_plane.ControlPlaneAuthError) as raised:
        control_plane.complete_run(
            session, base_url, worker_id, RUN_ID, ATTEMPT, "succeeded"
        )

    assert raised.value.status == 403


@responses.activate
def test_409_still_raises_run_lost_not_auth_error(
    session: requests.Session, base_url: str, worker_id: str
) -> None:
    responses.add(
        responses.POST,
        _worker_url(base_url, worker_id, f"runs/{RUN_ID}/events"),
        status=409,
    )

    with pytest.raises(control_plane.RunLostError):
        control_plane.post_event(
            session, base_url, worker_id, RUN_ID, ATTEMPT, "plan", "Started plan"
        )


@responses.activate
def test_poll_once_lets_an_auth_error_from_post_event_propagate_and_stops_the_heartbeat(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    model: ChatModel,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    started: list[worker.HeartbeatHandle] = []
    start_heartbeat = worker.start_heartbeat

    def record(*args: object, **kwargs: object) -> worker.HeartbeatHandle:
        handle = start_heartbeat(*args, **kwargs)
        started.append(handle)
        return handle

    monkeypatch.setattr(worker, "start_heartbeat", record)
    responses.add(responses.POST, _worker_url(base_url, worker_id, "claims"), json=RUN)
    responses.add(
        responses.POST,
        _worker_url(base_url, worker_id, f"runs/{RUN_ID}/events"),
        status=401,
    )

    with pytest.raises(control_plane.ControlPlaneAuthError):
        worker.poll_once(
            session, base_url, worker_id, model, api_key=API_KEY, tracer=tracer
        )

    assert not started[0].thread.is_alive()
    assert not any(call.request.url.endswith("/completion") for call in responses.calls)
