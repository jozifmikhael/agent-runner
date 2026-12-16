"""Log formats for the worker; `json` gives one object per line with the run's ids."""

import json
import logging
from contextvars import ContextVar
from datetime import UTC, datetime
from typing import Any

from opentelemetry import trace

LOG_FORMAT_ENV = "AGENT_LOG_FORMAT"
LOG_FORMAT_TEXT = "text"
LOG_FORMAT_JSON = "json"
TEXT_FORMAT = "%(asctime)s %(levelname)s %(message)s"

# Set by `process_run` for the whole run, so every log line inside it, from any thread
# that copied the context, names the run.
RUN_CONTEXT: ContextVar[tuple[str, int] | None] = ContextVar(
    "run_context", default=None
)


class JsonFormatter(logging.Formatter):
    def __init__(self, worker_id: str) -> None:
        super().__init__()
        self._worker_id = worker_id

    def format(self, record: logging.LogRecord) -> str:
        entry: dict[str, Any] = {
            "ts": datetime.fromtimestamp(record.created, UTC).strftime(
                "%Y-%m-%dT%H:%M:%S.%f"
            )[:-3]
            + "Z",
            "level": record.levelname,
            "logger": record.name,
            "message": record.getMessage(),
            "worker_id": self._worker_id,
        }
        run = RUN_CONTEXT.get()
        if run is not None:
            entry["run_id"], entry["attempt"] = run
        span_context = trace.get_current_span().get_span_context()
        if span_context.is_valid:
            entry["trace_id"] = trace.format_trace_id(span_context.trace_id)
            entry["span_id"] = trace.format_span_id(span_context.span_id)
        if record.exc_info:
            entry["exc"] = self.formatException(record.exc_info)
        return json.dumps(entry, ensure_ascii=False)
