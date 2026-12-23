"""HTTP helpers for the control plane's worker endpoints, one function per endpoint."""

import time
from typing import Any, NamedTuple

import requests
from opentelemetry import propagate

REQUEST_TIMEOUT_SECONDS = 5
# Only the back-off after a connection error or a 204 that clearly did not wait.
POLL_INTERVAL_SECONDS = 2
CLAIM_WAIT_SECONDS = 20
MAX_RETRY_AFTER_SECONDS = 30
MAX_RETRY_AFTER_DIGITS = 9
# A 204 that returns faster than this was not a long poll: a control plane that predates
# `waitSeconds` ignores it and answers at once, which would otherwise be a tight loop.
MIN_LONG_POLL_SECONDS = CLAIM_WAIT_SECONDS // 2

KIND_STAGE_STARTED = "stage_started"
KIND_STAGE_COMPLETED = "stage_completed"
# Mirrors TextLimits.MAX_OUTPUT_LENGTH on the control plane, which counts UTF-16 code
# units (a Java String.length()), not characters or bytes.
MAX_OUTPUT_LENGTH = 100_000
SURROGATE_PAIR_UNITS = 2
LAST_BMP_CODE_POINT = 0xFFFF
HTTP_UNAUTHORIZED = 401
HTTP_FORBIDDEN = 403
HTTP_TOO_MANY_REQUESTS = 429
HTTP_SERVER_ERROR = 500
TRANSIENT_ERRORS = (
    requests.ConnectionError,
    requests.Timeout,
    requests.exceptions.ChunkedEncodingError,
    requests.exceptions.ContentDecodingError,
    requests.exceptions.JSONDecodeError,
)


class RunLostError(Exception):
    """Raised on 409: the control plane no longer counts this worker as the holder.

    Not retried, because the run is already finished or held by another worker; retrying
    cannot win it back.
    """


class ControlPlaneAuthError(Exception):
    """Raised on 401 or 403: the control plane refused this worker's API key.

    Not retried, because the key does not change while the worker runs. Carries only the
    status, never the key or the response body.
    """

    def __init__(self, worker_id: str, status: int) -> None:
        super().__init__(
            f"control plane refused worker {worker_id}'s API key ({status})"
        )
        self.status = status


class _BearerAuth(requests.auth.AuthBase):
    """Set through `Session.auth` so a `.netrc` entry cannot replace the header."""

    def __init__(self, api_key: str) -> None:
        self._header = f"Bearer {api_key}"

    def __call__(self, request: requests.PreparedRequest) -> requests.PreparedRequest:
        request.headers["Authorization"] = self._header
        return request


class ClaimResult(NamedTuple):
    run: dict[str, Any] | None
    retry_after: float


class StageUsage(NamedTuple):
    model: str
    input_tokens: int
    output_tokens: int
    cache_read_input_tokens: int
    cache_creation_input_tokens: int


class Evaluation(NamedTuple):
    passed: bool
    score: float
    reasons: tuple[str, ...]


def new_session(api_key: str) -> requests.Session:
    session = requests.Session()
    session.auth = _BearerAuth(api_key)
    return session


def _raise_if_refused(response: requests.Response, worker_id: str) -> None:
    if response.status_code in (HTTP_UNAUTHORIZED, HTTP_FORBIDDEN):
        raise ControlPlaneAuthError(worker_id, response.status_code)


def storable_text(text: str) -> str:
    """Text the control plane accepts and UTF-8 can encode.

    A model reply can hold NUL, which is removed, or a lone surrogate, which becomes
    `?`. The control plane rejects both with 400.
    """
    return text.replace("\x00", "").encode("utf-8", errors="replace").decode("utf-8")


def _status_of(error: requests.RequestException) -> int | None:
    # `is None`, not truthiness: a Response with an error status is falsy.
    return None if error.response is None else error.response.status_code


def is_transient(error: requests.RequestException) -> bool:
    """Whether the same request may succeed later.

    Any other 4xx, or a URL that cannot be used, fails the same way every time.
    """
    if isinstance(error, requests.HTTPError):
        status = _status_of(error)
        return status is not None and (
            status == HTTP_TOO_MANY_REQUESTS or status >= HTTP_SERVER_ERROR
        )
    return isinstance(error, TRANSIENT_ERRORS)


def describe_error(error: requests.RequestException) -> str:
    """The class name and status only: the message holds the URL."""
    status = _status_of(error)
    name = type(error).__name__
    return name if status is None else f"{name} {status}"


def truncate_utf16(text: str, limit: int) -> str:
    """Cut `text` to `limit` UTF-16 code units, never splitting a surrogate pair.

    The control plane rejects a longer value with 400, so a long model answer is cut
    here, after `storable_text`.
    """
    text = storable_text(text)
    units = 0
    for index, char in enumerate(text):
        width = SURROGATE_PAIR_UNITS if ord(char) > LAST_BMP_CODE_POINT else 1
        if units + width > limit:
            return text[:index]
        units += width
    return text


def claim_run(session: requests.Session, base_url: str, worker_id: str) -> ClaimResult:
    """Claim the next queued run, waiting server-side up to CLAIM_WAIT_SECONDS.

    `retry_after` is how long to sleep before claiming again; 0 after a full long poll,
    because the wait already happened on the control plane.
    """
    started = time.monotonic()
    response = session.post(
        f"{base_url}/api/v1/workers/{worker_id}/claims",
        params={"waitSeconds": CLAIM_WAIT_SECONDS},
        # The read timeout must outlast the server's wait, or every idle poll times out.
        timeout=(REQUEST_TIMEOUT_SECONDS, CLAIM_WAIT_SECONDS + REQUEST_TIMEOUT_SECONDS),
    )
    if response.status_code == 204:
        return ClaimResult(None, _retry_delay(response, time.monotonic() - started))
    _raise_if_refused(response, worker_id)
    response.raise_for_status()
    run = response.json()
    # A `null` body is a fast empty answer, so without a delay the loop would spin.
    return ClaimResult(run, POLL_INTERVAL_SECONDS if run is None else 0)


def _retry_delay(response: requests.Response, waited_seconds: float) -> float:
    parsed = _parse_retry_after(response.headers.get("Retry-After"))
    delay = 0 if parsed is None else min(parsed, MAX_RETRY_AFTER_SECONDS)
    if waited_seconds < MIN_LONG_POLL_SECONDS:
        return max(delay, POLL_INTERVAL_SECONDS)
    return delay


def _parse_retry_after(value: str | None) -> int | None:
    """Return whole seconds, or None for anything but a plain non-negative integer.

    The header is untrusted input. The HTTP-date form is deliberately treated as absent.
    """
    if value is None or len(value) > MAX_RETRY_AFTER_DIGITS:
        return None
    if not (value.isascii() and value.isdigit()):
        return None
    return int(value)


def _trace_headers() -> dict[str, str]:
    """`traceparent` for the current span, so the control plane's spans join the run's
    trace; empty outside a span (the claim)."""
    headers: dict[str, str] = {}
    propagate.inject(headers)
    return headers


def post_event(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    run_id: str,
    attempt: int,
    stage: str,
    message: str,
    *,
    kind: str = KIND_STAGE_STARTED,
    output: str | None = None,
    usage: StageUsage | None = None,
) -> None:
    event_body: dict[str, Any] = {
        "attempt": attempt,
        "kind": kind,
        "stage": stage,
        "message": message,
    }
    if output is not None:
        event_body["output"] = truncate_utf16(output, MAX_OUTPUT_LENGTH)
    if usage is not None:
        event_body["usage"] = {
            "model": usage.model,
            "inputTokens": usage.input_tokens,
            "outputTokens": usage.output_tokens,
            "cacheReadInputTokens": usage.cache_read_input_tokens,
            "cacheCreationInputTokens": usage.cache_creation_input_tokens,
        }
    response = session.post(
        f"{base_url}/api/v1/workers/{worker_id}/runs/{run_id}/events",
        json=event_body,
        headers=_trace_headers(),
        timeout=REQUEST_TIMEOUT_SECONDS,
    )
    if response.status_code == 409:
        raise RunLostError(
            f"Post run event failed, run {run_id} is not owned by {worker_id}"
        )
    _raise_if_refused(response, worker_id)
    response.raise_for_status()


def complete_run(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    run_id: str,
    attempt: int,
    status: str,
    result: str | None = None,
    message: str | None = None,
    *,
    evaluation: Evaluation | None = None,
) -> None:
    completion_body: dict[str, Any] = {"attempt": attempt, "status": status}
    if result is not None:
        completion_body["result"] = truncate_utf16(result, MAX_OUTPUT_LENGTH)
    if message is not None:
        completion_body["message"] = message
    if evaluation is not None:
        completion_body["evaluation"] = {
            "passed": evaluation.passed,
            "score": evaluation.score,
            "reasons": list(evaluation.reasons),
        }
    response = session.post(
        f"{base_url}/api/v1/workers/{worker_id}/runs/{run_id}/completion",
        json=completion_body,
        headers=_trace_headers(),
        timeout=REQUEST_TIMEOUT_SECONDS,
    )
    if response.status_code == 409:
        raise RunLostError(
            f"Complete run failed, run {run_id} is not owned by {worker_id}"
        )
    _raise_if_refused(response, worker_id)
    response.raise_for_status()


def send_heartbeat(
    session: requests.Session,
    base_url: str,
    worker_id: str,
    run_id: str,
    attempt: int,
) -> None:
    heartbeat_body = {"attempt": attempt}
    response = session.post(
        f"{base_url}/api/v1/workers/{worker_id}/runs/{run_id}/heartbeat",
        json=heartbeat_body,
        headers=_trace_headers(),
        timeout=REQUEST_TIMEOUT_SECONDS,
    )
    if response.status_code == 409:
        raise RunLostError(
            f"Heartbeat failed, run {run_id} is not owned by {worker_id}"
        )
    _raise_if_refused(response, worker_id)
    response.raise_for_status()
