---
paths:
  - "worker/**"
---

# Worker conventions

Examples below are excerpts from `worker/worker.py` and `worker/control_plane.py`.

- **Model calls live in `worker/llm.py`.** `worker.py` and `agent.py` see only the `ChatModel`
  protocol; `AGENT_LLM` picks the backend and has no default, so a worker never spends money unless
  told to.
- **HTTP only.** The worker talks to the control plane's `/api/v1/workers/{workerId}/...`
  endpoints and nothing else — never the database, never another worker. The one exception is the
  model provider, which only `worker/llm.py` calls.
- **Stage errors decide the outcome, one branch per error:** `process_run` decides plan and implement
  errors, and `_verify_and_finish` decides verify errors. A plan or implement error completes the run as `failed`, keeping the implement stage's text when it produced any. A
  verify error completes the run as `succeeded` with a failing evaluation, so a person decides; it
  never completes as passed. An overloaded `ModelCallError` completes its run and then re-raises, so
  `poll_once` backs off. A `ModelUnavailableError` never completes the run: it is left to its lease
  and `main` exits `EXIT_MODEL_CONFIG`.
- **Exit codes are named and documented.** Each non-zero code `main` returns is a constant
  (`EXIT_MODEL_CONFIG`) listed with its meaning in the README. A startup error the worker can name
  is caught and mapped to its code, not left to a traceback.
- **One loop iteration lives in `poll_once`**; `run_loop` is only `while True: poll_once(...)`, so
  every loop decision is a plain, unit-testable function call.
- **One function per endpoint**, taking the shared `requests.Session`, `base_url`, and
  `worker_id` explicitly (no globals). Every request carries `timeout=REQUEST_TIMEOUT_SECONDS`.
- **Map status codes deliberately before `raise_for_status()`.** `204` from a claim means no work;
  `409` means this worker no longer holds the run, so raise `RunLostError` and stop work on that
  run — do not retry the same request:

  ```python
  if response.status_code == 409:
      raise RunLostError(
          f"Post run event failed, run {run_id} is not owned by {worker_id}"
      )
  response.raise_for_status()
  ```

  A `401` or `403` raises `ControlPlaneAuthError` through `_raise_if_refused` before
  `raise_for_status()`, carrying only the status (never the key or the body); `main` exits
  `EXIT_AUTH_CONFIG`. It is not retried.

- **Every write carries the claimed `attempt`**, read from the claim response and passed along
  explicitly. It is the fencing token: a worker that lost its lease holds a stale `attempt` and is
  refused with `409`, even if it is the same worker that later reclaims the run.
- **Background threads** (the heartbeat):
  - get their own `requests.Session`, because a `Session` is not safe to share across threads;
  - wait with `stop.wait(INTERVAL)` on a `threading.Event`, never `time.sleep`, so stopping is
    immediate;
  - report a lost run through a second `Event` that the main thread checks between stages and
    before completing, never by raising across threads;
  - are always `join()`ed in a `finally`, and joined with a timeout before any call that stops them;
  - report *every* exit other than a requested stop: the loop is wrapped so any exception sets the
    lost `Event` before re-raising. A thread that dies quietly is worse than one never started.
- **A heartbeat that fails transiently is retried on the next interval**: check `409` first (lost,
  stop), then catch `requests.RequestException`, which covers `ConnectionError`, `Timeout` (a
  `ReadTimeout` is not a `ConnectionError`) and the `HTTPError` from `raise_for_status()`. Give up
  only when no renewal has succeeded for a full lease, measured on `time.monotonic()` from the
  **last successful renewal**, with the lease length read from the claim response.
- **Values from responses that steer control flow are untrusted** (`Retry-After`, lease times).
  Parse each in one function that bounds its length, rejects anything malformed as `None`, and
  clamps the result (`_parse_retry_after`). No path may sleep zero after a fast empty response.
- Type hints on every signature, using built-in generics and `|` unions:

  ```python
  def claim_run(
      session: requests.Session, base_url: str, worker_id: str
  ) -> ClaimResult:
  ```

- Docstrings (the Python equivalent of Javadoc) follow the comment rule in `CLAUDE.md`: only on
  complex functions, explaining *why* — the constraint, race, or decision behind the code. Never
  add one to a simple function whose name and signature say it all. Format per PEP 257: triple
  double quotes, a one-line summary ending in a period, and a blank line before any detail.
  Inline `#` comments follow the same rule: only for a non-obvious *why*.

  Redundant — restates the name and signature, so leave it out:

  ```python
  def complete_run(...) -> None:
      """Update run status to succeeded/failed."""
  ```

  The tone to match — says what the code cannot:

  ```python
  class RunLostError(Exception):
      """Raised on 409: the control plane no longer counts this worker as the holder.

      Not retried, because the run is already finished or held by another worker; retrying
      cannot win it back.
      """
  ```

  An inline comment in the same tone (illustrative):

  ```python
  # 204 is the normal idle case, not an error, so check it before raise_for_status().
  if response.status_code == 204:
      return None
  ```

- Runtime dependencies are pinned in `requirements.txt`; test and lint tools in
  `requirements-dev.txt`, which includes it. Install both inside `worker/.venv`.
