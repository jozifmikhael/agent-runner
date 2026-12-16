import io
import json
import logging
import os
import re
from collections.abc import Iterator
from typing import Any

import pytest
import requests
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import (
    InMemorySpanExporter,
)

import control_plane
import llm
import worker
from log_format import JsonFormatter

TRACE_ID_PATTERN = re.compile(r"[0-9a-f]{32}")
STAGE_SPAN_COUNT = 3


@pytest.fixture
def log_stream(worker_id: str) -> Iterator[io.StringIO]:
    stream = io.StringIO()
    handler = logging.StreamHandler(stream)
    handler.setFormatter(JsonFormatter(worker_id))
    logger = logging.getLogger("worker")
    previous_level = logger.level
    logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    yield stream
    logger.removeHandler(handler)
    logger.setLevel(previous_level)


def test_a_traced_run_completes_and_its_json_logs_carry_its_ids(
    session: requests.Session,
    client_session: requests.Session,
    base_url: str,
    worker_id: str,
    claimed_run: dict[str, Any],
    log_stream: io.StringIO,
) -> None:
    exporter = InMemorySpanExporter()
    provider = TracerProvider()
    provider.add_span_processor(SimpleSpanProcessor(exporter))

    worker.process_run(
        session,
        base_url,
        worker_id,
        claimed_run,
        llm.FakeModel(),
        api_key=os.environ["AGENT_RUNNER_API_KEY"],
        tracer=provider.get_tracer("contract"),
    )

    run_id = claimed_run["id"]
    response = client_session.get(
        f"{base_url}/api/v1/runs/{run_id}",
        timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
    )
    response.raise_for_status()
    assert response.json()["status"] == "succeeded"

    spans = exporter.get_finished_spans()
    assert sorted(span.name for span in spans if span.name == "run") == ["run"]
    assert len([span for span in spans if span.name.startswith("stage ")]) == (
        STAGE_SPAN_COUNT
    )
    trace_ids = {span.context.trace_id for span in spans}
    assert len(trace_ids) == 1
    run_lines = [
        line
        for line in map(json.loads, log_stream.getvalue().splitlines())
        if line.get("run_id") == run_id
    ]
    assert run_lines
    assert {line["trace_id"] for line in run_lines} == {f"{trace_ids.pop():032x}"}
    assert all(TRACE_ID_PATTERN.fullmatch(line["trace_id"]) for line in run_lines)
