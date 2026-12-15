import json
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest
import requests
import responses
from keys import API_KEY
from opentelemetry import trace
from opentelemetry.sdk.trace import ReadableSpan, TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor, SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import (
    InMemorySpanExporter,
)
from opentelemetry.trace import StatusCode
from scripted import GOOD_VERDICT, ScriptedModel, reply

import llm
import tracing
import worker

RUN = {
    "id": "run-1",
    "task": "SECRET-TASK-TEXT",
    "attempt": 2,
    "claimedAt": "2026-11-28T15:56:00.100Z",
    "leaseExpiresAt": "2026-11-28T15:56:20.100Z",
}
HAPPY_PATH = (reply("1. plan"), reply("SECRET-MODEL-TEXT"), reply(GOOD_VERDICT))
TRACEPARENT = "traceparent"
STAGE_SPAN_COUNT = 3


@pytest.fixture
def exporter() -> InMemorySpanExporter:
    return InMemorySpanExporter()


@pytest.fixture
def real_tracer(exporter: InMemorySpanExporter) -> trace.Tracer:
    provider = TracerProvider()
    provider.add_span_processor(SimpleSpanProcessor(exporter))
    return provider.get_tracer("test")


def _add_endpoints(base_url: str, worker_id: str) -> None:
    run_url = f"{base_url}/api/v1/workers/{worker_id}/runs/{RUN['id']}"
    responses.add(responses.POST, f"{run_url}/events", status=201)
    responses.add(responses.POST, f"{run_url}/completion", status=200)


def _trace_id_of(traceparent: str) -> int:
    return int(traceparent.split("-")[1], 16)


def _spans_by_name(exporter: InMemorySpanExporter) -> dict[str, ReadableSpan]:
    return {span.name: span for span in exporter.get_finished_spans()}


def _no_heartbeat(monkeypatch: pytest.MonkeyPatch) -> None:
    class Done:
        def join(self) -> None:
            pass

    monkeypatch.setattr(
        worker,
        "start_heartbeat",
        lambda *_, **__: worker.HeartbeatHandle(
            Done(), threading.Event(), threading.Event()
        ),
    )


@responses.activate
def test_run_requests_carry_one_trace(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    real_tracer: trace.Tracer,
    exporter: InMemorySpanExporter,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _no_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)

    worker.process_run(
        session,
        base_url,
        worker_id,
        RUN,
        ScriptedModel(*HAPPY_PATH),
        api_key=API_KEY,
        tracer=real_tracer,
    )

    run_span = _spans_by_name(exporter)["run"]
    headers = [call.request.headers[TRACEPARENT] for call in responses.calls]
    assert len(headers) == 7
    assert {_trace_id_of(header) for header in headers} == {run_span.context.trace_id}


@responses.activate
def test_claim_request_has_no_traceparent(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    real_tracer: trace.Tracer,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _no_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)
    responses.add(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        json=RUN,
        status=200,
    )

    worker.poll_once(
        session,
        base_url,
        worker_id,
        ScriptedModel(*HAPPY_PATH),
        api_key=API_KEY,
        tracer=real_tracer,
    )

    claim = responses.calls[0].request
    assert "/claims" in claim.url
    assert TRACEPARENT not in claim.headers
    assert all(TRACEPARENT in call.request.headers for call in responses.calls[1:])


@responses.activate
def test_stage_spans_are_children_of_the_run_span_with_usage_attributes(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    real_tracer: trace.Tracer,
    exporter: InMemorySpanExporter,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _no_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)
    usage = llm.Usage(11, 22, 33, 44)

    worker.process_run(
        session,
        base_url,
        worker_id,
        RUN,
        ScriptedModel(
            reply("1. plan", usage=usage),
            reply("poem", usage=usage),
            reply(GOOD_VERDICT, usage=usage, stop_reason=None),
        ),
        api_key=API_KEY,
        tracer=real_tracer,
    )

    spans = _spans_by_name(exporter)
    run_span = spans["run"]
    assert set(spans) == {"run", "stage plan", "stage implement", "stage verify"}
    assert run_span.attributes == {
        "agent_runner.run_id": "run-1",
        "agent_runner.attempt": 2,
    }
    for name in ("stage plan", "stage implement", "stage verify"):
        assert spans[name].parent.span_id == run_span.context.span_id
    assert spans["stage plan"].attributes == {
        "agent_runner.model": "claude-test",
        "agent_runner.input_tokens": 11,
        "agent_runner.output_tokens": 22,
        "agent_runner.cache_read_input_tokens": 33,
        "agent_runner.cache_creation_input_tokens": 44,
        "agent_runner.stop_reason": "end_turn",
    }
    assert "agent_runner.stop_reason" not in spans["stage verify"].attributes


@responses.activate
def test_failed_stage_span_has_error_status_with_class_name_only(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    real_tracer: trace.Tracer,
    exporter: InMemorySpanExporter,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _no_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)

    with pytest.raises(llm.ModelCallError):
        worker.process_run(
            session,
            base_url,
            worker_id,
            RUN,
            ScriptedModel(llm.ModelCallError("RateLimitError", overloaded=True)),
            api_key=API_KEY,
            tracer=real_tracer,
        )

    spans = _spans_by_name(exporter)
    for name in ("stage plan", "run"):
        assert spans[name].status.status_code == StatusCode.ERROR
        assert spans[name].status.description == "ModelCallError"
        assert spans[name].events == ()


@responses.activate
def test_no_span_attribute_contains_task_or_model_text(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    real_tracer: trace.Tracer,
    exporter: InMemorySpanExporter,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _no_heartbeat(monkeypatch)
    _add_endpoints(base_url, worker_id)

    worker.process_run(
        session,
        base_url,
        worker_id,
        RUN,
        ScriptedModel(*HAPPY_PATH),
        api_key=API_KEY,
        tracer=real_tracer,
    )

    exported = json.dumps(
        [
            {
                "attributes": dict(span.attributes),
                "events": [event.name for event in span.events],
                "status": span.status.description,
            }
            for span in exporter.get_finished_spans()
        ]
    )
    assert "SECRET" not in exported


@responses.activate
def test_heartbeat_carries_the_run_trace(
    base_url: str,
    worker_id: str,
    real_tracer: trace.Tracer,
    exporter: InMemorySpanExporter,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setattr(worker, "HEARTBEAT_INTERVAL_SECONDS", 0.01)
    sent = threading.Event()
    seen: list[str] = []

    def record(request: requests.PreparedRequest):
        seen.append(request.headers[TRACEPARENT])
        sent.set()
        return (200, {}, json.dumps({"leaseExpiresAt": "2026-01-01T00:00:30Z"}))

    responses.add_callback(
        responses.POST,
        f"{base_url}/api/v1/workers/{worker_id}/runs/run-1/heartbeat",
        callback=record,
    )

    with real_tracer.start_as_current_span("run") as run_span:
        handle = worker.start_heartbeat(
            base_url, worker_id, "run-1", 1, 30, api_key=API_KEY
        )
        assert sent.wait(timeout=2)
        worker.stop_heartbeat(handle)

    assert _trace_id_of(seen[0]) == run_span.get_span_context().trace_id


def test_build_tracer_provider_adds_no_exporter_without_endpoint() -> None:
    provider = tracing.build_tracer_provider("worker-1", None)

    processors = provider._active_span_processor._span_processors
    assert processors == ()
    assert provider.resource.attributes["service.name"] == "agent-runner-worker"
    assert provider.resource.attributes["service.instance.id"] == "worker-1"
    assert provider.sampler.get_description().startswith(
        "ParentBased{root:AlwaysOnSampler"
    )
    with provider.get_tracer("t").start_as_current_span("s") as span:
        assert span.get_span_context().is_valid


def test_build_tracer_provider_adds_exporter_with_endpoint() -> None:
    provider = tracing.build_tracer_provider("worker-1", "http://collector.test:4318")

    processors = provider._active_span_processor._span_processors
    assert [type(processor) for processor in processors] == [BatchSpanProcessor]
    provider.shutdown()


def test_exporter_posts_otlp_json_to_v1_traces(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    requests_seen: list[tuple[str, str, bytes]] = []

    class Collector(BaseHTTPRequestHandler):
        def do_POST(self) -> None:
            length = int(self.headers["Content-Length"])
            requests_seen.append(
                (self.path, self.headers["Content-Type"], self.rfile.read(length))
            )
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", "2")
            self.end_headers()
            self.wfile.write(b"{}")

        def log_message(self, format: str, *args: object) -> None:
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Collector)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        endpoint = f"http://127.0.0.1:{server.server_port}"
        monkeypatch.setenv(tracing.OTLP_ENDPOINT_ENV, endpoint)
        monkeypatch.setenv("no_proxy", "127.0.0.1")
        monkeypatch.setenv("NO_PROXY", "127.0.0.1")
        provider = tracing.build_tracer_provider("worker-1", endpoint)
        with provider.get_tracer("t").start_as_current_span("s"):
            pass
        provider.shutdown()
    finally:
        server.shutdown()
        server.server_close()

    assert len(requests_seen) == 1
    path, content_type, body = requests_seen[0]
    assert path == "/v1/traces"
    assert content_type.startswith("application/json")
    payload = json.loads(body)
    assert "resourceSpans" in payload
    assert b"agent-runner-worker" in body
    assert b'"s"' in body


def test_tracing_imports_no_protobuf() -> None:
    tracing.build_tracer_provider("worker-1", "http://collector.test:4318").shutdown()

    assert "google.protobuf" not in sys.modules


def test_global_tracer_provider_is_untouched() -> None:
    before = trace.get_tracer_provider()

    tracing.build_tracer_provider("worker-1", "http://collector.test:4318").shutdown()

    assert trace.get_tracer_provider() is before
    assert not isinstance(before, TracerProvider)
