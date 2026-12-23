"""The worker against a real control plane whose completion answers go wrong."""

import logging
import threading
from collections.abc import Iterator
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest
import requests
from conftest import MAX_CLAIMS_PER_RUN, submit_run
from opentelemetry import trace

import control_plane
import worker
from llm import FakeModel

FORWARDED_HEADERS = ("Authorization", "Content-Type")
SERVICE_UNAVAILABLE = 503
TERMINAL_STATUSES = ("succeeded", "failed", "awaiting_approval")

log = logging.getLogger(__name__)


class _FaultyProxy(ThreadingHTTPServer):
    """Forwards everything, except that the first completion of `run_id` goes wrong."""

    daemon_threads = True

    def __init__(self, target: str, *, forward_first: bool) -> None:
        super().__init__(("127.0.0.1", 0), _ProxyHandler)
        self.target = target
        self.forward_first = forward_first
        self.run_id: str | None = None
        self.completions: list[str] = []

    @property
    def url(self) -> str:
        return f"http://127.0.0.1:{self.server_port}"


class _ProxyHandler(BaseHTTPRequestHandler):
    server: _FaultyProxy

    def do_POST(self) -> None:
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        completes = self.path.endswith(f"/runs/{self.server.run_id}/completion")
        if not (completes and not self.server.completions):
            status = self._forward(body, answer=True)
            if completes:
                self.server.completions.append(str(status))
        elif self.server.forward_first:
            status = self._forward(body, answer=False)
            self.server.completions.append(f"{status}, answer dropped")
            self.close_connection = True
        else:
            self.server.completions.append("not forwarded, answered 503")
            self.send_response(SERVICE_UNAVAILABLE)
            self.send_header("Content-Length", "0")
            self.end_headers()

    def _forward(self, body: bytes, *, answer: bool) -> int:
        upstream = requests.post(
            self.server.target + self.path,
            data=body,
            headers={
                name: self.headers[name]
                for name in FORWARDED_HEADERS
                if name in self.headers
            },
            timeout=control_plane.CLAIM_WAIT_SECONDS
            + control_plane.REQUEST_TIMEOUT_SECONDS,
        )
        if answer:
            self.send_response(upstream.status_code)
            self.send_header("Content-Length", str(len(upstream.content)))
            self.end_headers()
            self.wfile.write(upstream.content)
        return upstream.status_code

    def log_message(self, format: str, *args: object) -> None:
        return None


@pytest.fixture
def proxy(request: pytest.FixtureRequest, base_url: str) -> Iterator[_FaultyProxy]:
    with _FaultyProxy(base_url, forward_first=request.param) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        yield server
        server.shutdown()


@pytest.mark.parametrize(
    ("proxy", "expected"),
    [
        pytest.param(True, ["200, answer dropped", "409"], id="answer-lost"),
        pytest.param(False, ["not forwarded, answered 503", "200"], id="unavailable"),
    ],
    indirect=["proxy"],
)
def test_a_run_survives_a_completion_that_goes_wrong(
    session: requests.Session,
    client_session: requests.Session,
    base_url: str,
    worker_id: str,
    proxy: _FaultyProxy,
    expected: list[str],
) -> None:
    run_id = submit_run(client_session, base_url)
    proxy.run_id = run_id
    api_key = session.auth._header.removeprefix("Bearer ")  # type: ignore[union-attr]

    for _ in range(MAX_CLAIMS_PER_RUN):
        worker.poll_once(
            session,
            proxy.url,
            worker_id,
            FakeModel(),
            api_key=api_key,
            tracer=trace.NoOpTracer(),
        )
        run = client_session.get(
            f"{base_url}/api/v1/runs/{run_id}",
            timeout=control_plane.REQUEST_TIMEOUT_SECONDS,
        ).json()
        if run["status"] in TERMINAL_STATUSES:
            break

    log.info("run %s: %s, completions %s", run_id, run["status"], proxy.completions)
    assert proxy.completions == expected
    assert (run["status"], run["attempt"]) == ("succeeded", 1)
    assert [e["kind"] for e in run["events"]].count("completed") == 1
