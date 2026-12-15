import json
import threading
from typing import Any

import pytest
import requests
import responses
from keys import API_KEY
from opentelemetry.trace import Tracer
from scripted import BAD_VERDICT, GOOD_VERDICT, USAGE, ScriptedModel, reply

import agent
import control_plane
import llm
import worker
from llm import ChatModel, FakeModel

# Not 1, so a worker that hardcoded the first attempt would be caught.
RUN = {
    "id": "run-1",
    "task": "write a haiku",
    "attempt": 2,
    "claimedAt": "2026-11-28T15:56:00.100Z",
    "leaseExpiresAt": "2026-11-28T15:56:20.100Z",
}
RUN_LEASE_SECONDS = 20.0
HAPPY_PATH = (reply("1. plan"), reply("the poem"), reply(GOOD_VERDICT))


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
    monkeypatch: pytest.MonkeyPatch,
    lost: threading.Event | None = None,
    started_with: list[tuple] | None = None,
) -> tuple[_FakeHeartbeatThread, threading.Event]:
    fake_thread = _FakeHeartbeatThread()
    stop = threading.Event()
    lost = lost if lost is not None else threading.Event()

    def fake_start(*args: object, **_: object) -> worker.HeartbeatHandle:
        if started_with is not None:
            started_with.append(args)
        return worker.HeartbeatHandle(fake_thread, stop, lost)

    monkeypatch.setattr(worker, "start_heartbeat", fake_start)
    return fake_thread, stop


def _add_endpoints(base_url: str, worker_id: str, event_status: int = 201) -> None:
    run_url = f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN['id']}"
    responses.add(responses.POST, f"{run_url}/events", status=event_status)
    responses.add(responses.POST, f"{run_url}/completion", status=200)


def _bodies(suffix: str) -> list[dict[str, Any]]:
    return [
        json.loads(call.request.body)
        for call in responses.calls
        if call.request.url.endswith(suffix)
    ]


def _run(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    model: ChatModel,
    tracer: Tracer,
) -> None:
    worker.process_run(
        session, base_url, worker_id, RUN, model, api_key=API_KEY, tracer=tracer
    )


@responses.activate
def test_process_run_reports_each_stage_then_completes_succeeded_with_result(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    started_with: list[tuple] = []
    fake_thread, stop = _patch_heartbeat(monkeypatch, started_with=started_with)
    _add_endpoints(base_url, worker_id)
    model = ScriptedModel(*HAPPY_PATH)

    _run(session, base_url, worker_id, model, tracer)

    events = _bodies("/events")
    assert [(e["stage"], e["kind"]) for e in events] == [
        (stage, kind)
        for stage in agent.STAGES
        for kind in ("stage_started", "stage_completed")
    ]
    assert all(e["attempt"] == RUN["attempt"] for e in events)
    completed = [e for e in events if e["kind"] == "stage_completed"]
    assert [e["output"] for e in completed] == ["1. plan", "the poem", GOOD_VERDICT]
    assert completed[0]["usage"] == {
        "model": "claude-test",
        "inputTokens": USAGE.input_tokens,
        "outputTokens": USAGE.output_tokens,
        "cacheReadInputTokens": USAGE.cache_read_input_tokens,
        "cacheCreationInputTokens": USAGE.cache_creation_input_tokens,
    }
    assert _bodies("/completion") == [
        {
            "attempt": RUN["attempt"],
            "status": "succeeded",
            "result": "the poem",
            "evaluation": {"passed": True, "score": 1.0, "reasons": ["ok"]},
        }
    ]
    assert started_with == [
        (base_url, worker_id, RUN["id"], RUN["attempt"], RUN_LEASE_SECONDS)
    ]
    # The heartbeat thread is stopped and joined on the normal exit path.
    assert stop.is_set()
    assert fake_thread.join_calls == 1


@responses.activate
def test_process_run_passes_the_plan_and_result_to_the_next_stage(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)
    model = ScriptedModel(*HAPPY_PATH)

    _run(session, base_url, worker_id, model, tracer)

    implement_request, verify_request = model.requests[1], model.requests[2]
    assert "<plan>\n1. plan\n</plan>" in implement_request["user"]
    assert "<result>\nthe poem\n</result>" in verify_request["user"]


@responses.activate
def test_process_run_completes_succeeded_with_a_failing_evaluation_when_verify_fails(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)
    model = ScriptedModel(reply("1. plan"), reply("the poem"), reply(BAD_VERDICT))

    _run(session, base_url, worker_id, model, tracer)

    assert _bodies("/completion") == [
        {
            "attempt": RUN["attempt"],
            "status": "succeeded",
            "result": "the poem",
            "evaluation": {"passed": False, "score": 0.2, "reasons": ["no"]},
        }
    ]


@responses.activate
def test_process_run_skips_verify_and_reports_the_guard_reason_for_blank_output(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)
    model = ScriptedModel(reply("1. plan"), reply("  \n"))

    _run(session, base_url, worker_id, model, tracer)

    assert len(model.requests) == 2
    assert {e["stage"] for e in _bodies("/events")} == {
        agent.STAGE_PLAN,
        agent.STAGE_IMPLEMENT,
    }
    completion = _bodies("/completion")[0]
    assert completion["status"] == "succeeded"
    assert completion["evaluation"] == {
        "passed": False,
        "score": 0.0,
        "reasons": ["output is blank"],
    }


@responses.activate
def test_process_run_sends_the_unreadable_evaluation_when_verify_is_truncated(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)
    model = ScriptedModel(
        reply("1. plan"),
        reply("the poem"),
        reply('{"passed": tr', stop_reason="max_tokens"),
    )

    _run(session, base_url, worker_id, model, tracer)

    assert _bodies("/completion") == [
        {
            "attempt": RUN["attempt"],
            "status": "succeeded",
            "result": "the poem",
            "message": "verify failed: output truncated",
            "evaluation": {
                "passed": False,
                "score": 0.0,
                "reasons": ["evaluation unreadable"],
            },
        }
    ]


@responses.activate
def test_process_run_sends_unreadable_evaluation_when_verify_raises_a_model_call_error(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)
    model = ScriptedModel(
        reply("1. plan"), reply("the poem"), llm.ModelCallError("BadRequestError")
    )

    _run(session, base_url, worker_id, model, tracer)

    completion = _bodies("/completion")[0]
    assert completion["status"] == "succeeded"
    assert completion["result"] == "the poem"
    assert completion["message"] == "verify failed: BadRequestError"
    assert completion["evaluation"]["reasons"] == ["evaluation unreadable"]


@responses.activate
def test_process_run_completes_then_reraises_an_overload_during_verify(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)
    model = ScriptedModel(
        reply("1. plan"),
        reply("the poem"),
        llm.ModelCallError("OverloadedError", overloaded=True),
    )

    with pytest.raises(llm.ModelCallError):
        _run(session, base_url, worker_id, model, tracer)

    completion = _bodies("/completion")[0]
    assert completion["status"] == "succeeded"
    assert completion["message"] == "verify failed: OverloadedError"


@responses.activate
def test_process_run_posts_usage_without_output_and_fails_on_a_refusal(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)
    model = ScriptedModel(reply("I cannot help", stop_reason="refusal"))

    _run(session, base_url, worker_id, model, tracer)

    completed = _bodies("/events")[1]
    assert completed["kind"] == "stage_completed"
    assert "output" not in completed
    assert completed["usage"]["outputTokens"] == USAGE.output_tokens
    completion = _bodies("/completion")[0]
    assert completion["status"] == "failed"
    assert completion["message"] == agent.MESSAGE_REFUSED
    assert "result" not in completion
    assert "evaluation" not in completion
    assert len(model.requests) == 1


@responses.activate
def test_process_run_sends_the_partial_result_when_implement_is_truncated(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)
    model = ScriptedModel(
        reply("1. plan"), reply("half a po", stop_reason="max_tokens")
    )

    _run(session, base_url, worker_id, model, tracer)

    assert "output" not in _bodies("/events")[3]
    completion = _bodies("/completion")[0]
    assert completion["status"] == "failed"
    assert completion["message"] == agent.MESSAGE_TRUNCATED
    assert completion["result"] == "half a po"
    assert "evaluation" not in completion


@responses.activate
def test_process_run_fails_only_that_run_on_a_model_call_error(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    fake_thread, _ = _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)
    model = ScriptedModel(llm.ModelCallError("APIConnectionError"))

    _run(session, base_url, worker_id, model, tracer)

    completion = _bodies("/completion")[0]
    assert completion["status"] == "failed"
    assert completion["message"] == "APIConnectionError"
    assert "evaluation" not in completion
    assert fake_thread.join_calls == 1


@responses.activate
def test_process_run_fails_the_run_then_reraises_an_overload(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)
    model = ScriptedModel(llm.ModelCallError("OverloadedError", overloaded=True))

    with pytest.raises(llm.ModelCallError):
        _run(session, base_url, worker_id, model, tracer)

    assert _bodies("/completion")[0]["message"] == "OverloadedError"


@responses.activate
def test_process_run_does_not_complete_the_run_when_the_model_is_unavailable(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    fake_thread, stop = _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)
    model = ScriptedModel(llm.ModelUnavailableError("AuthenticationError"))

    with pytest.raises(llm.ModelUnavailableError):
        _run(session, base_url, worker_id, model, tracer)

    assert _bodies("/completion") == []
    assert stop.is_set()
    assert fake_thread.join_calls == 1


@responses.activate
def test_process_run_joins_heartbeat_thread_when_run_lost_mid_stage(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    fake_thread, stop = _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id, event_status=409)

    with pytest.raises(control_plane.RunLostError):
        _run(session, base_url, worker_id, FakeModel(), tracer)

    assert stop.is_set()
    assert fake_thread.join_calls == 1


@responses.activate
def test_process_run_stops_before_next_stage_when_heartbeat_reports_loss(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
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
    model = ScriptedModel(*HAPPY_PATH)

    with pytest.raises(control_plane.RunLostError):
        _run(session, base_url, worker_id, model, tracer)

    assert [e["stage"] for e in _bodies("/events")] == [agent.STAGES[0]]
    assert len(model.requests) == 1
    assert not any("/completion" in call.request.url for call in responses.calls)
    assert stop.is_set()
    assert fake_thread.join_calls == 1


@responses.activate
def test_process_run_reports_nothing_for_a_call_that_outlasted_the_lease(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    lost = threading.Event()
    _patch_heartbeat(monkeypatch, lost=lost)
    _add_endpoints(base_url, worker_id)

    class LoseLeaseDuringCall(ScriptedModel):
        def reply(self, **request: Any) -> llm.ModelReply:
            lost.set()
            return super().reply(**request)

    model = LoseLeaseDuringCall(reply("1. plan"))

    with pytest.raises(control_plane.RunLostError):
        _run(session, base_url, worker_id, model, tracer)

    assert [e["kind"] for e in _bodies("/events")] == ["stage_started"]
    assert _bodies("/completion") == []


@responses.activate
def test_process_run_joins_heartbeat_thread_on_keyboard_interrupt(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    fake_thread, stop = _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)

    def interrupt(self: FakeModel, **_: object) -> llm.ModelReply:
        raise KeyboardInterrupt

    monkeypatch.setattr(FakeModel, "reply", interrupt)

    with pytest.raises(KeyboardInterrupt):
        _run(session, base_url, worker_id, FakeModel(), tracer)

    assert stop.is_set()
    assert fake_thread.join_calls == 1
    assert _bodies("/completion") == []


@responses.activate
def test_process_run_with_the_fake_model_succeeds_end_to_end(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    monkeypatch: pytest.MonkeyPatch,
    tracer: Tracer,
) -> None:
    _patch_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)

    _run(session, base_url, worker_id, FakeModel(), tracer)

    completion = _bodies("/completion")[0]
    assert completion["status"] == "succeeded"
    assert completion["result"] == f"Result for: {RUN['task']}"
