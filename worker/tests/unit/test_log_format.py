import io
import json
import logging
import re
from collections.abc import Iterator
from typing import Any

import pytest
from opentelemetry.sdk.trace import TracerProvider

import log_format
from log_format import JsonFormatter

WORKER_ID = "worker-1"
TRACE_ID_PATTERN = re.compile(r"[0-9a-f]{32}")
SPAN_ID_PATTERN = re.compile(r"[0-9a-f]{16}")
TIMESTAMP_PATTERN = re.compile(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z")


@pytest.fixture
def stream() -> Iterator[io.StringIO]:
    stream = io.StringIO()
    handler = logging.StreamHandler(stream)
    handler.setFormatter(JsonFormatter(WORKER_ID))
    logger = logging.getLogger("test_log_format")
    logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    yield stream
    logger.removeHandler(handler)


def _line(stream: io.StringIO) -> dict[str, Any]:
    return json.loads(stream.getvalue().splitlines()[-1])


def test_json_log_line_has_run_context_and_trace_ids(stream: io.StringIO) -> None:
    tracer = TracerProvider().get_tracer("test")
    token = log_format.RUN_CONTEXT.set(("run-1", 3))
    try:
        with tracer.start_as_current_span("run"):
            logging.getLogger("test_log_format").info("run %s: héllo", "run-1")
    finally:
        log_format.RUN_CONTEXT.reset(token)

    line = _line(stream)
    assert line["message"] == "run run-1: héllo"
    assert line["level"] == "INFO"
    assert line["logger"] == "test_log_format"
    assert line["worker_id"] == WORKER_ID
    assert TIMESTAMP_PATTERN.fullmatch(line["ts"])
    assert (line["run_id"], line["attempt"]) == ("run-1", 3)
    assert TRACE_ID_PATTERN.fullmatch(line["trace_id"])
    assert SPAN_ID_PATTERN.fullmatch(line["span_id"])
    assert "h\u00e9llo" in stream.getvalue()


def test_json_log_line_outside_a_run_has_no_run_fields(stream: io.StringIO) -> None:
    logging.getLogger("test_log_format").info("no work")

    line = _line(stream)
    assert set(line) == {"ts", "level", "logger", "message", "worker_id"}


def test_json_log_includes_traceback_on_exception(stream: io.StringIO) -> None:
    try:
        raise ValueError("boom")
    except ValueError:
        logging.getLogger("test_log_format").exception("failed")

    exc = _line(stream)["exc"]
    assert exc.startswith("Traceback")
    assert "ValueError: boom" in exc


def test_text_format_is_unchanged() -> None:
    record = logging.LogRecord("n", logging.WARNING, "f.py", 1, "msg %s", ("x",), None)

    line = logging.Formatter(log_format.TEXT_FORMAT).format(record)

    assert re.fullmatch(r"\d{4}-\d\d-\d\d \d\d:\d\d:\d\d,\d{3} WARNING msg x", line)
