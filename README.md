# agent-runner

A distributed agent execution platform. A control plane owns run state and hands tasks to a fleet
of workers; workers execute an agent loop and report progress back over HTTP.

## Architecture

| Component                            | Stack                              | Responsibility                                                      |
| ------------------------------------ | ---------------------------------- | ------------------------------------------------------------------- |
| **Control plane** (`control-plane/`) | Java 21, Spring Boot 4.1, Postgres | Owns all run state; hands out work via an atomic claim              |
| **Worker** (`worker/`)               | Python                             | Claims a run, executes stages, reports back over HTTP               |
| **Postgres**                         | Docker Compose                     | Current state and append-only event history; schema owned by Flyway |

Workers never talk to each other or to the database directly — only to the control plane over HTTP.

## Prerequisites

- JDK 21
- Docker Desktop
- Python 3.12 (worker)

## Getting started

The fastest way to run the control plane needs only Docker running — no `.env`, no Compose:

```sh
cd control-plane
./gradlew bootTestRun
```

This starts a throwaway Postgres (Testcontainers) and applies Flyway migrations on startup. It
binds to `http://127.0.0.1:8080`; override with `./gradlew bootTestRun --args=--server.port=<n>`.
The database is discarded when the process stops, so use it for live checks, not for data you
want to keep.

For a persistent dev database:

1. Create `.env` at the repo root (read by Docker Compose):

   ```env
   DATABASE=agent_runner
   DATABASE_USER=postgres
   DATABASE_PASSWORD=admin
   ```

2. Start Postgres:

   ```sh
   docker compose up -d
   ```

3. Run the control plane:

   ```sh
   cd control-plane
   ./gradlew bootRun
   ```

   It binds to `http://127.0.0.1:8080` and applies Flyway migrations on startup.

## Running a worker

From `worker/`, with a virtualenv (`python -m venv .venv`, then
`.venv/bin/python -m pip install -r requirements-dev.txt`; `.venv/Scripts/python.exe` on Windows):

```sh
AGENT_RUNNER_API_KEY=ar_test-worker-1-key-not-a-secret0000000000000 AGENT_LLM=fake .venv/bin/python worker.py worker-1
```

The key above is the public test key for `worker-1`; a real deployment gets its worker keys from the control plane's operator.

| Variable                      | Meaning                                                                                                                                                                                                                                                                                                            |
| ----------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `AGENT_RUNNER_API_KEY`        | **Required**: this worker's API key, bound to its worker id, sent as a bearer token on every request and never logged. Missing, empty, or containing a space or a character outside printable ASCII exits `4` before any request.                                                                                  |
| `AGENT_LLM`                   | **Required**, no default: `fake` (deterministic text, no network, no credential), `anthropic` (real model calls) or `claude-code` (stages run through your local Claude Code CLI on your claude.ai subscription login). Unset or anything else exits `3` before claiming a run.                                    |
| `AGENT_FAKE_EVAL`             | Only for `AGENT_LLM=fake`: `pass` (default when unset or empty) or `fail`, which makes the fake verify stage report a failing evaluation. Any other value exits `3` before claiming a run. Ignored for `anthropic` and `claude-code`.                                                                              |
| `AGENT_MODEL`                 | Model id for `anthropic`; default `claude-opus-5-5`. For `claude-code`: `sonnet` (default), `opus`, `haiku`, or a full `claude-opus-…`, `claude-sonnet-…` or `claude-haiku-…` id. Fable and `[1m]` models are refused because print mode bills them to usage credits without asking. Opus is not on every plan.    |
| `CONTROL_PLANE_URL`           | Default `http://127.0.0.1:8080`.                                                                                                                                                                                                                                                                                   |
| `AGENT_LOG_FORMAT`            | `text` (default when unset or empty) or `json`: one object per line on stderr with `ts`, `level`, `logger`, `message` and `worker_id`; inside a run also `run_id` and `attempt`; under a span `trace_id` and `span_id`; a logged exception adds `exc`. Anything else exits `5` before any request.                 |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | OTLP/HTTP trace endpoint (JSON bodies), e.g. `http://jaeger:4318` (`/v1/traces` is appended). Unset or empty (the default): spans exist, so the control plane's spans still join the run's trace, but nothing is exported. A collector that is down drops spans; runs never wait on it. Spans are flushed on exit. |

`AGENT_LLM=anthropic` makes paid calls. The SDK reads its credential from the environment
(`ANTHROPIC_API_KEY`) or an `ant auth login` profile; it is never passed on a command line or
logged. Tests, CI and agents always use `fake`. A run goes through three stages, `plan`,
`implement` and `verify`; each reports its output and token usage, and the run's `result` is the
implement text. A run that produced a result always completes `succeeded` with that result and
its `evaluation`; the gate (below) decides between `succeeded` and `awaiting_approval`. Before
verify, cheap guards check the result (blank, or only the task restated); a failing guard skips
verify and sends a failing evaluation with its reason. A verify that is refused, truncated, empty
or hits a model error sends an "evaluation unreadable" evaluation with the message
`verify failed: <cause>`, so a person sees the run. `failed` means no result was produced: the plan
or implement reply was refused or truncated, or the model call failed.

Exit codes: `0` after Ctrl+C, `3` when the model cannot be used (`AGENT_LLM` unset or invalid,
`AGENT_FAKE_EVAL` invalid with the fake backend, a rejected credential, no access to the model, the spend limit reached, or the model unreachable
at startup; for `claude-code` also the `claude` executable missing, or a shim with no native `claude.exe` in its npm package, not signed in with a claude.ai subscription, a subscription usage limit reached, or the CLI rejecting its arguments or printing output the worker cannot read), `4` when the API key is missing or invalid, or the control plane refuses it
(401/403), `5` when `AGENT_LOG_FORMAT` is not `text` or `json`. When either happens mid-run the
claimed run is not completed: its lease lapses and the run is requeued.

### Using your Claude subscription (`claude-code`)

- **Personal use only.** Anthropic does not allow third-party developers to offer claude.ai login
  or rate limits for their products. Run this backend only on your own machine with your own
  login, and do not offer it to, or run it for, anyone else. Point the worker only at a control
  plane whose client keys only you hold: every task submitted there runs on your login.
- It shares your subscription's usage limits with interactive Claude Code and claude.ai. Each run
  makes three CLI calls, and several workers drain the allowance faster. When a limit is hit, the
  worker exits `3` and the run is requeued when its lease lapses.
- Turn off usage credits (extra usage) on your account before using it: the worker cannot tell
  whether a request bills to them.
- Setup: Claude Code from its native installer or from npm (`npm install -g
@anthropic-ai/claude-code --allow-scripts=@anthropic-ai/claude-code`; the flag is needed on npm 12
  and later, which skip install scripts by default). After an npm install the worker runs the native
  `bin/claude.exe` inside the package, never the `.cmd`/`.ps1` shim. Sign in with `claude auth login`
  using your claude.ai account. The worker removes API keys
  (`ANTHROPIC_API_KEY`, `ANTHROPIC_AUTH_TOKEN`), `CLAUDE_CODE_OAUTH_TOKEN`, `ANTHROPIC_BASE_URL`,
  the model overrides (`ANTHROPIC_MODEL`, `ANTHROPIC_DEFAULT_OPUS_MODEL`,
  `ANTHROPIC_DEFAULT_SONNET_MODEL`, `ANTHROPIC_DEFAULT_HAIKU_MODEL`, `ANTHROPIC_SMALL_FAST_MODEL`)
  and `CLAUDE_CODE_ENABLE_TELEMETRY` from the CLI's environment. So the CLI cannot fall back to API
  billing, use another login or host, remap `sonnet` to another model, or export telemetry.
- If the worker exits `3` with `ClaudeCodeNotRunnableError` after an npm install, npm skipped the
  package's install script (npm 12 and later skip it by default), so `bin/claude.exe` is still the
  1 KB placeholder. Run the script yourself: `node "$(npm root -g)/@anthropic-ai/claude-code/install.cjs"`
  (Git Bash or PowerShell), or reinstall with
  `npm install -g @anthropic-ai/claude-code --allow-scripts=@anthropic-ai/claude-code`.
- Run: `AGENT_RUNNER_API_KEY=<this worker's key> AGENT_LLM=claude-code .venv/bin/python worker.py worker-1`
  (Windows: `.venv/Scripts/python.exe`).
- Text only: every tool, MCP server, hook, skill, plugin, CLAUDE.md, memory and settings file is
  turned off. The task is sent on stdin from a fresh empty temp directory, and no session is saved.

## Dashboard

`dashboard/` is a Vite + React + TypeScript app that lists runs, shows a run's event timeline,
lets you submit a task, and updates live from `GET /runs/stream`. Its Overview page (`/overview`)
shows `GET /runs/stats`, refreshed every 10 s while the tab is visible. It needs Node 22 and a control
plane on `http://127.0.0.1:8080` (the dev and preview servers proxy `/api` there).

```sh
cd dashboard
npm ci --ignore-scripts   # install exactly what package-lock.json says, without running install scripts
npm run dev               # http://localhost:5173
npm run build             # type-check and build into dist/
npm run preview           # serve dist/ with the same /api proxy
npm test                  # Vitest + Testing Library, no control plane needed
npm run lint && npm run format:check
```

The dev and preview proxies add `Authorization: Bearer $AGENT_RUNNER_CLIENT_KEY` to every `/api`
request when the variable is set, so the browser never holds the key (`EventSource` cannot set
headers either). `npm test` and `npm run build` do not need it. A key with a space or a character outside
printable ASCII is rejected at startup.

End-to-end tests (`npm run test:e2e`, Playwright) drive the built app against a live control plane.
Run `npm run build` first and `npx playwright install chromium` once, then start a control plane
with `./gradlew bootTestRun` in `control-plane/` (a throwaway database; prefer it to `bootRun`, which
uses the dev database). For a control plane on another port set `CONTROL_PLANE_URL` for both the
preview proxy and the tests, e.g. `CONTROL_PLANE_URL=http://127.0.0.1:8090 npm run test:e2e`. Two control planes on one
machine each need their own management port too: add `--management.server.port=<m>`.

The suite needs two keys and fails without them (`E2E_WORKER_ID` defaults to `e2e-worker`). Stop any
running `npm run preview` first: Playwright reuses it with the environment it started with.

```sh
AGENT_RUNNER_CLIENT_KEY=ar_test-client-key-not-a-secret000000000000000 \
AGENT_RUNNER_E2E_WORKER_KEY=ar_test-e2e-worker-key-not-a-secret00000000000 npm run test:e2e
```

The API types in `src/api/schema.ts` are generated from `control-plane/openapi.json`; after the API
changes, regenerate the OpenAPI file (see "API description") and then run `npm run gen:api` and
commit both. The package lock must be written by npm 11 (`npx npm@11 install --ignore-scripts`):
Node 22's bundled npm 10 cannot resolve it, though it installs from the lock fine.

## Container images

Each component has a `Dockerfile` in its folder. Build one with
`docker build -t agent-runner/<name>:local <dir>`, where `<name>` and `<dir>` are `control-plane`,
`worker` or `dashboard`. Images are built locally and never published. No image contains a key or a
key hash, and each refuses to work without one. Every example publishes ports with
`-p 127.0.0.1:<host>:<container>` only.

**control-plane** listens on 8080 (the API) and 8081 (management). Never publish 8081: the actuator
is open to anyone who reaches it.

```sh
docker run -d --name control-plane -p 127.0.0.1:8080:8080 \
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://<db-host>:5432/agent_runner \
  -e DATABASE_USER -e DATABASE_PASSWORD \
  -e AGENTRUNNER_AUTH_CLIENTS_0_NAME=<client> -e AGENTRUNNER_AUTH_CLIENTS_0_SHA256=<hash> \
  -e AGENTRUNNER_AUTH_WORKERS_0_WORKERID=<worker-id> -e AGENTRUNNER_AUTH_WORKERS_0_SHA256=<hash> \
  agent-runner/control-plane:local
```

`SPRING_DATASOURCE_URL` must be set: the built-in default points at `localhost`, which inside the
container is the container itself. `<hash>` is the `sha256` line from
[Generating a key](#generating-a-key). Key hashes are `AGENTRUNNER_AUTH_CLIENTS_<n>_NAME` /
`_SHA256` and `AGENTRUNNER_AUTH_WORKERS_<n>_WORKERID` / `_SHA256`. There is no dash after `AGENT`:
Boot drops it, and with a dash nothing binds and every call gets 401.

**worker**: the command is the worker id, and `AGENT_RUNNER_API_KEY` is that worker id's key.
`CONTROL_PLANE_URL` is required: the default is the container's own loopback.

```sh
docker run --rm -e AGENT_RUNNER_API_KEY -e AGENT_LLM=fake \
  -e CONTROL_PLANE_URL=http://<control-plane-host>:8080 agent-runner/worker:local worker-1
```

`AGENT_LLM` is `fake` or `anthropic`. `claude-code` exits 3, because the `claude` CLI is not in the
image. The only real model in a container is the paid API (`anthropic` with `ANTHROPIC_API_KEY`),
which only a person runs, by hand. Exit codes: 3 for model config, 4 for the key, 5 for the log format.

**dashboard** serves the built app and proxies `/api/v1/runs` to the control plane, adding the
client key, on port 8080.

```sh
docker run -d --name dashboard -p 127.0.0.1:8090:8080 -e AGENT_RUNNER_CLIENT_KEY \
  -e CONTROL_PLANE_UPSTREAM=http://<control-plane-host>:8080 agent-runner/dashboard:local
```

`AGENT_RUNNER_CLIENT_KEY` is required. `CONTROL_PLANE_UPSTREAM` is an `http://host[:port]` origin,
default `http://control-plane:8080`. nginx resolves it once at start, so restart the dashboard when
the control plane's address changes. The dashboard answers only `Host: localhost` and
`Host: 127.0.0.1` (any other Host gets `421`, which stops DNS rebinding from using its key), so
reach it by one of those names. Anyone who can reach the dashboard has its client key's rights
(submit, approve): do not publish it beyond 127.0.0.1 without an authenticating proxy in front.

## Deploying

`deploy/compose.yaml` runs Postgres, the control plane, two workers (`worker-1`, `worker-2`) and
the dashboard as Compose project `agent-runner-deploy`, with structured logs. It builds the
images from this repository. The dev Postgres from the root `docker-compose.yml` (project
`agent-runner`) shares no container or volume with it, so both can run at once.

1. Copy `deploy/.env.example` to `deploy/.env` (ignored by git).
2. Generate three keys (dashboard, `worker-1`, `worker-2`) as in
   [Generating a key](#generating-a-key), and fill in each key and its hash. Set `DATABASE`,
   `DATABASE_USER` and `DATABASE_PASSWORD`.
3. `docker compose -f deploy/compose.yaml up -d --build --wait`
4. Open `http://127.0.0.1:8080` (`DASHBOARD_PORT` changes the port).

Every key and hash is required: a missing one stops `config` and `up`. A `change-me` hash stops the
control plane at startup, and a `change-me` `DASHBOARD_KEY` stops the dashboard, so `up --wait`
fails. `docker compose logs <service>` shows why. Compose interpolates the values in
`deploy/.env`: single-quote one that contains `$` (for example `DATABASE_PASSWORD='pa$word'`).
To check the configuration use `docker compose config -q` or `config --no-interpolate`; plain
`config` prints every key.

`AGENT_LLM` is `fake` by default. To use the paid API, a person changes `AGENT_LLM` to `anthropic`
and adds `ANTHROPIC_API_KEY=...` to their own `deploy/.env` by hand; the key is never committed.

**Observability.** Add the overlay with `-f deploy/compose.yaml -f deploy/compose.observability.yaml`
(or `COMPOSE_FILE=deploy/compose.yaml:deploy/compose.observability.yaml`; Windows uses `;` as the
separator (`COMPOSE_PATH_SEPARATOR`), so pass `-f` for each file there). It starts Prometheus on
`127.0.0.1:9090`, scraping the control plane's `/actuator/prometheus`, and Jaeger on
`127.0.0.1:16686`, receiving traces from the control plane and the workers over OTLP. Both keep
their data in memory only.

**Adding a worker.** Add a `worker-<n>` service to `deploy/compose.yaml` like `worker-2`, generate a
key for it, add `WORKER_<n>_KEY` and `WORKER_<n>_KEY_SHA256` to `deploy/.env`, and add
`AGENTRUNNER_AUTH_WORKERS_<m>_WORKERID` / `_SHA256` to the control plane's environment (see
[Authentication](#authentication)); use index 3 or higher, because the desktop overlay takes 2
([Desktop start](#desktop-start)). When using the observability overlay, also add
`OTEL_EXPORTER_OTLP_ENDPOINT: http://jaeger:4318` to the new worker in
`compose.observability.yaml`. Use one service per worker id: a key is bound to one id, so
`deploy.replicas` does not work.

**Security.** The dashboard is published on `127.0.0.1` only, and anyone who reaches it has full
client rights. A fronting proxy runs on the same host and connects to `127.0.0.1:<DASHBOARD_PORT>`;
making that work for a browser (Host and Origin) is not covered here. The desktop overlay
(below) also publishes the control plane's API port, never 8081, on `127.0.0.1` only. Never
publish 8081, the control plane's management port. `docker compose down -v` deletes the `pgdata` volume, and with it
all runs. CI runs this stack, with the overlay, in the _Images: build and smoke test_ job.

### Desktop start

On Windows, two double-click files run the deployment above without a terminal: `Start agent-runner.cmd`
starts Postgres, the control plane and the dashboard from `deploy/compose.yaml`, runs one worker on
the host (so `AGENT_LLM=claude-code` can use your own Claude Code login), waits until everything
answers and opens the browser. `Stop agent-runner.cmd` stops what Start started. The launcher is
`deploy/desktop/desktop.py`.

**Prerequisites:** Docker Desktop, Python 3.12+, an internet connection for the first start (it installs
the worker's Python packages), and JDK 21, needed only once to generate the keys
([Generating a key](#generating-a-key)). No Node.

**One-time setup**

1. Copy `deploy/.env.example` to `deploy/.env`.
2. Generate four keys (dashboard, `worker-1`, `worker-2` and `desktop-worker`) and fill in each key
   and its hash: `DASHBOARD_KEY`, `WORKER_1_KEY`, `WORKER_2_KEY` and `DESKTOP_WORKER_KEY` with their
   `*_SHA256` lines. Set `DATABASE`, `DATABASE_USER` and `DATABASE_PASSWORD`. A `change-me` left
   anywhere in the file stops Start with a message.
3. Set `DESKTOP_AGENT_LLM` (below). It has no default.

The first Start creates the worker's environment worker\.venv and installs worker\requirements.txt into
it, which takes a minute or two. A later Start installs again only when worker\requirements.txt has
changed (for example after git pull) or worker\.venv was deleted. If it fails twice, delete
worker\.venv and Start again.

**Daily use.** Double-click Start. The Start window runs the worker and shows its log: keep it open.
Closing it with X stops only the worker (the control plane and the dashboard keep running); double-click
Start again to run a worker again. Double-click Stop to end the worker and stop the services Start
started. Starting while Start already runs only opens the browser. If you end the launcher alone
(Task Manager "End task" on its `python.exe`), the worker keeps running: end it in Task Manager too, or
the next Start runs a second `desktop-worker`; attempt fencing keeps runs correct, but it wastes
model calls.

**Backends** (`DESKTOP_AGENT_LLM`, and optionally `DESKTOP_AGENT_MODEL`):

| Value         | Meaning                                                                                                                                                        |
| ------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `fake`        | No model calls. The example's value.                                                                                                                           |
| `claude-code` | Every task runs on your Claude subscription login. Turn off extra usage first ([Using your Claude subscription](#using-your-claude-subscription-claude-code)). |
| `anthropic`   | Paid API calls with your own credential.                                                                                                                       |

The public test keys are refused unless the backend is `fake`: a task runs on your login, so the keys
that open the dashboard must be your own.

**Ports.** The dashboard uses `DASHBOARD_PORT` (default 8080) and the control plane `CONTROL_PLANE_PORT`
(default 8180). Both bind to `127.0.0.1`, and every API call still needs a key. If another program
holds a port, Start says so and changes nothing.

**How it relates to the Compose deployment.** It is the same project, `agent-runner-deploy`, with the
same `pgdata` volume, so runs survive restarts (`docker compose down -v` deletes them). The overlay
`deploy/compose.desktop.yaml` adds the control plane's published port and the key of `desktop-worker`
at auth index 2. Start runs neither `worker-1` nor `worker-2`, and not Prometheus or Jaeger (add the
observability overlay by hand if you want them). Stop stops only the services Start started, recorded
in `deploy/desktop/.state/`. Docker restarts started services when Docker itself starts
(`restart: unless-stopped`), without a worker until you run Start again.

- Starting while the Compose deployment runs recreates the control plane once (with the dashboard), to
  add the desktop port and key.
- A later `docker compose -f deploy/compose.yaml up -d` without the desktop overlay removes the desktop
  worker's key, and the Start window then shows that the control plane refused the key; run Start again.
- A worker you added at auth index 2 before this change must move to index 3, because the desktop
  overlay replaces index 2.

**What CI tests and what you check on Windows.** CI runs the launcher's unit tests, and in the
_Images: build and smoke test_ job starts the stack through `desktop.py start` on Linux: the first start creating the worker's environment, a refused port,
a run completed by the host worker, a second start that starts nothing, and a stop that ends only what
Start started. It cannot test a double-click, Docker Desktop, or your Claude login. On Windows, check
once: (0) with no worker\.venv, the first Start creates it and installs the packages, and the next Start does not install again; (1) with Docker Desktop stopped, Start explains it and waits for a key press; (2) with
`DESKTOP_AGENT_LLM=fake`, Start opens the dashboard and a submitted task succeeds; (3) Start again opens
the browser and Task Manager shows one `worker.py desktop-worker` worker (the venv's `python.exe` and its
child interpreter); (4) Stop closes the Start window and stops the services, and leaves the root dev
Postgres running; (5) closing the Start window with X ends the worker; (6) with another program on port
8080, Start says so; (7) `claude-code` while not signed in explains it, and after `claude auth login` a
task succeeds; (8) after a reboot, Start shows the earlier runs.

## Operating

Health is served on a separate management port, `127.0.0.1:8081` (`management.server.port`), so the
API port never serves `/actuator`. The management port is bound to localhost like the API. Two
instances on one machine need distinct ports: pass `--management.server.port=<m>` to the second.

| URL                              | Meaning                                                                                                                                                                                                                |
| -------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `GET /actuator/health/liveness`  | `200 {"status":"UP"}` while the process runs. Never checks the database or the listener, so an outage there does not restart the process.                                                                              |
| `GET /actuator/health/readiness` | `200 {"status":"UP"}` only when the application is accepting traffic, the database answers and the notification listener holds its `LISTEN` connection; otherwise `503` (`DOWN`, or `OUT_OF_SERVICE` during shutdown). |
| `GET /actuator/health`           | The aggregate status only; no component names, database URL or error text.                                                                                                                                             |

A readiness `DOWN` because of the listener means long-poll claims would wait out their deadline
instead of being woken; it clears once the listener reconnects.

### Metrics

`GET /actuator/prometheus` on the management port serves the Prometheus text format; the API port
does not serve it. No series carries a run id, worker id, client name, task or idempotency key.
Counters start at zero on every start (Prometheus handles the reset) and are per instance.

| Series                                                  | Type    | Labels                                                           | Meaning                                                                                                                                          |
| ------------------------------------------------------- | ------- | ---------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------ |
| `agent_runner_runs_submitted_total`                     | counter | none                                                             | Runs created by a submit or a retry; an idempotent replay is not counted.                                                                        |
| `agent_runner_runs_finished_total`                      | counter | `status` = `succeeded`/`failed`/`cancelled`                      | Runs that reached a final status: a completion (not one held for approval), a decision, a lease sweep that failed the run, or a cancel.          |
| `agent_runner_claim_wait_seconds_count`, `_sum`, `_max` | timer   | `result` = `claimed`/`empty`                                     | Time each claim request took, from entry to return. `_count{result="claimed"}` is the number of claims.                                          |
| `agent_runner_lease_expirations_total`                  | counter | `outcome` = `requeued`/`failed`                                  | Runs whose lease the sweep found expired.                                                                                                        |
| `agent_runner_queue_depth`                              | gauge   | none                                                             | QUEUED runs at the last refresh.                                                                                                                 |
| `agent_runner_runs_awaiting_approval`                   | gauge   | none                                                             | AWAITING_APPROVAL runs at the last refresh.                                                                                                      |
| `agent_runner_llm_tokens_total`                         | counter | `model`, `kind` = `input`/`output`/`cache_read`/`cache_creation` | Tokens workers reported on stage events. A model name that is malformed, or beyond the first 16 distinct names since start, is labelled `other`. |

The two gauges are recounted every `agent-runner.metrics.gauge-refresh-interval` (default `5s`) and
read from memory on a scrape, so a scrape never queries the database. They are `NaN` until the
first refresh, and keep their last value if a refresh fails. Each instance reports the whole
database, so aggregate them across instances with `max`, not `sum`.

### Tracing

Every request is a trace span named from the method and URI template (`http get /api/v1/runs/{runId}`),
with `service.name` = `control-plane`. An incoming W3C `traceparent` makes it a child of the
caller's span; a missing or malformed one starts a new trace. Spans carry no bodies, header values
or task text. All requests are sampled (`management.tracing.sampling.probability: 1.0`).

| Variable                                                | Meaning                                                                                                                                                                                                                             |
| ------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT` | OTLP/HTTP trace endpoint, e.g. `http://jaeger:4318/v1/traces`. Unset (the default): spans are not exported and nothing connects out. A collector that is down drops spans; requests never wait on it.                               |
| `LOGGING_STRUCTURED_FORMAT_CONSOLE`                     | Set to `ecs` for JSON log lines. A line written under a span carries its ids in the fields `traceId` and `spanId` (32 and 16 hex characters); the default console format stays human-readable and shows them in the line's bracket. |

The worker starts the trace: each run is a span `run` with one child span per stage (`stage plan`,
`stage implement`, `stage verify`), and its event, heartbeat and completion requests carry
`traceparent`, so the control plane's spans join it. The claim is not traced. Span attributes hold
only ids, the model name, the stop reason and token counts, never task or model text, and an error
status carries only the exception's class name.

## API

All paths are under `/api/v1`. Client endpoints manage runs; worker endpoints claim and report.
Errors use Problem Details (RFC 9457).

### Authentication

Every `/api/v1` request carries `Authorization: Bearer <key>`. A key is `ar_` plus 43 URL-safe
base64 characters (32 random bytes). The control plane stores only the SHA-256 of each key, as 64
lowercase hex characters, and never the key. A **client** key may call `/api/v1/runs/**`; a
**worker** key is bound to one worker id and may call only `/api/v1/workers/{workerId}/**` for that
id. Without a valid key a request gets `401` (`unauthenticated`, with
`WWW-Authenticate: Bearer realm="agent-runner"`); with a key that may not call the endpoint, `403`
(`forbidden`). CORS preflights, the actuator (management port) and the API description need no key.

Configure the hashes by property (`application.yaml`, or any Spring Boot property source):

```yaml
agent-runner:
  auth:
    clients:
      - name: dashboard
        sha256: <64 hex characters>
    workers:
      - worker-id: worker-1
        sha256: <64 hex characters>
```

or by environment variable (Boot drops the dash in `agent-runner`):
`AGENTRUNNER_AUTH_CLIENTS_0_NAME`, `AGENTRUNNER_AUTH_CLIENTS_0_SHA256`,
`AGENTRUNNER_AUTH_WORKERS_0_WORKERID`, `AGENTRUNNER_AUTH_WORKERS_0_SHA256` (index `1`, `2`, ... for
more). A hash that is not 64 lowercase hex characters, a pasted key in place of its hash, or a
duplicate hash, client name or worker id stops the application at startup, with a message that
names the property and never its value. With no keys configured the application starts, logs a
warning, and refuses every `/api/v1` request. Changes take effect on restart.

Give each worker its key as `AGENT_RUNNER_API_KEY` (see "Running a worker") and the dashboard's dev
and preview proxies the client key as `AGENT_RUNNER_CLIENT_KEY` (see "Dashboard"). `./gradlew
bootTestRun` configures the public test keys (`TestApiKeys` in `control-plane/src/testFixtures`):
`ar_test-client-key-not-a-secret000000000000000` for client `test-client`, and the keys of workers
`worker-1`, `worker-2`, `contract-worker` and `e2e-worker` (for example
`ar_test-worker-1-key-not-a-secret0000000000000`), and
`ar_test-contract-limit-key-not-a-secret0000000` for client `contract-limit-client`, which only the
rate-limit contract test uses. They are fixtures, not secrets: never configure
them anywhere else.

#### Generating a key

Generate one key per client name or worker id, locally, from `control-plane/` (`gradlew.bat -q
classes` in cmd or PowerShell). `java` on `PATH` must be JDK 21 or later (see _Prerequisites_); an
older one fails with `UnsupportedClassVersionError` and prints no key.

```sh
./gradlew -q classes
java -cp build/classes/java/main dev.agentrunner.controlplane.auth.ApiKeyGenerator
```

It prints two lines, `key: ar_...` and `sha256: <64 hex characters>`. Keep the key for the worker
(`AGENT_RUNNER_API_KEY`) or the dashboard (`AGENT_RUNNER_CLIENT_KEY`). Put only the `sha256` into
configuration: `agent-runner.auth.*.sha256`, or `AGENTRUNNER_AUTH_*_SHA256` in the environment. A
reused key is a duplicate hash and stops startup.

Never run it through a Gradle task (Gradle copies task output into its daemon log, which would
write the key to disk) and never in CI (a CI log is public).

### Limits

- **Submit rate limit.** Each client (by key name) may call `POST /api/v1/runs` and
  `POST /api/v1/runs/{runId}/retry`, which share one bucket, at most
  `agent-runner.rate-limit.submit-per-minute` times a minute (default `60`): a token bucket of that
  size, refilled continuously. A request with no token left gets `429` (`rate-limited`) with
  `Retry-After` in seconds. Every request spends a token, including an idempotent replay and one
  with an invalid body. Workers are not limited. A request with no valid key gets `401` and spends
  nothing.
- **Request size.** A request whose `Content-Length` exceeds `agent-runner.limits.max-request-bytes`
  (default `1MB`, 1,048,576 bytes) gets `413` (`payload-too-large`) before its body is read, on
  every path and before the key is checked. A request with any `Transfer-Encoding` (a chunked body)
  gets `411` (`length-required`): send a `Content-Length`. Both answers close the connection. The
  limit covers the largest valid request, a completion with a fully escaped 100,000-character
  `result`. Tomcat reads and discards up to its `maxSwallowSize` (2 MiB by default, unchanged) of an
  unread body so the client can see the answer; a client that keeps sending past that may see the
  connection reset instead of the `413`.
- **Per instance.** Each control plane process keeps its own buckets in memory, and a restart
  refills them. With N control planes behind one address the effective submit limit is N times the
  setting.

### Client

| Method & path                 | Success                   | Purpose                                                                                             |
| ----------------------------- | ------------------------- | --------------------------------------------------------------------------------------------------- |
| `POST /runs`                  | `201` + `Location`        | Submit a task                                                                                       |
| `GET /runs`                   | `200`                     | List runs, newest first, one page at a time                                                         |
| `GET /runs/stream`            | `200` `text/event-stream` | Hear about run changes as they happen                                                               |
| `GET /runs/workers`           | `200`                     | List workers: busy, idle or offline, with their current run and recent counts                       |
| `GET /runs/stats`             | `200`                     | Queue counts, hourly run counts, stage times and tokens for the last `hours` (1 to 168, default 24) |
| `GET /runs/{runId}`           | `200`                     | Read a run with its event history                                                                   |
| `POST /runs/{runId}/decision` | `200`                     | Approve or reject a run held in `awaiting_approval`                                                 |
| `POST /runs/{runId}/cancel`   | `200`                     | Cancel a `queued` or `running` run                                                                  |
| `POST /runs/{runId}/retry`    | `201` + `Location`        | Queue a new run with a finished run's task, priority and tags                                       |

`POST /runs` and `POST /runs/{runId}/retry` answer `503` Problem Details with `Retry-After` once `agent-runner.queue.max-depth`
runs (default `1000`) are `queued`. The limit is approximate: concurrent submits can overshoot it by
the number of requests in flight. A retry with an existing `Idempotency-Key` is answered (`200`, or
`422` for a different request) before the limit is checked, so it returns the original run even when
the queue is full, except in the narrow window where the original submission has not yet committed.

`POST /runs` takes `{"task": "<text>"}` and two optional fields: `priority` (`low` | `normal` |
`high`, default `normal`) and `tags` (up to 10, each 1-32 lowercase letters, digits or hyphens
starting with a letter or digit, no duplicates, default `[]`). Workers claim the highest priority
first, then the oldest, so a `low` run waits for as long as any `normal` or `high` run is queued.
Tags are returned in the order sent. A `task` containing the NUL character or an unpaired surrogate
gets `400`.

`POST /runs` accepts an optional `Idempotency-Key` header (1-128 characters of letters, digits,
underscore, or hyphen) so a client can safely retry after a timeout without creating a second run:

- First request with a key: creates the run, `201` + `Location`.
- Same key, same `task`, `priority` and `tags` (in the same order): `200` with the existing run and the same `Location`; no new row.
- Same key, a different `task`, `priority` or `tags`: `422` Problem Details.
- No key: unchanged behaviour.

Keys never expire yet.

#### Listing runs

`GET /runs?status=<status>&tag=<tag>&q=<text>&limit=<1..100>&cursor=<cursor>` returns
`{"items": [<run>...], "nextCursor": "..." | null}`, newest first (`created_at`, then `id`, both
descending). `status` is optional and one of `queued`, `running`, `succeeded`, `failed`, `awaiting_approval`, `cancelled`; `limit`
defaults to `20`. `tag=<tag>` keeps the runs carrying that exact tag, and `q=<1-100 characters>` the
runs whose `task` contains it (case-insensitive; `%`, `_` and `\` match literally). Both combine
with `status`. `nextCursor` is `null` on the last page; otherwise pass it back as `cursor`,
together with the same `status`, `tag` and `q`, to get the next page. A cursor is opaque: only ever
send back one the server gave you. A bad `status`, `tag`, `q`, `limit`, or `cursor` is a `400`
(`validation-failed`).

Paging is keyset-based, so a deep page costs as much as the first, and runs submitted while you
page never shift or repeat the rows you have not reached yet. They sort ahead of your cursor, so
you will not see them until you start again from the first page.

Each event in a run's `events` carries its own `id` (a number that grows with every event), and
its `output` and `usage` when a worker reported them. Each event also carries `attempt` and
`workerId`, the attempt and worker that wrote it (for `lease_expired`, the ones whose lease
expired); both are `null` on `approved`, `rejected`, and events written before this change, and on `cancelled` for a run that was queued. The run itself carries `result` (the final
answer a worker sent on completion, `null` until then) and `usage`: the sum of `inputTokens`,
`outputTokens`, `cacheReadInputTokens` and `cacheCreationInputTokens` over every event of every
attempt, or `null` when no event reported usage. `result` and `output` are model text: stored and
returned as data, never interpreted. The stream's `run-event` carries `usage` but never `output`.

#### Live stream

`GET /runs/stream` is a [Server-Sent Events](https://html.spec.whatwg.org/multipage/server-sent-events.html)
stream (`Accept: text/event-stream`; `curl -N` shows it). It sends:

| Event                    | Data                                 | When                                                                                                 |
| ------------------------ | ------------------------------------ | ---------------------------------------------------------------------------------------------------- |
| `run`                    | The run, as in `GET /runs`           | A run row changes: submit, claim, stage change, completion, decision, cancel, requeue, failure       |
| `run-event`              | The event, with its `runId` and `id` | An event is appended                                                                                 |
| `: keep-alive` (comment) | none                                 | Every `agent-runner.stream.keep-alive-interval` (default `15s`), so proxies keep the connection open |

A heartbeat renewing a lease is not a change and sends nothing. A `run` event always carries the
run's state at the moment it was sent, which can already be newer than the change that triggered
it; treat each one as "this is the run now".

The stream sends only what happens while you are connected. **After a reconnect, nothing missed is
replayed: re-fetch `GET /runs` and carry on from the stream.** A connection also ends after
`agent-runner.stream.timeout` (default `30m`); a browser's `EventSource` reconnects by itself, so
treat every reconnect as a reason to re-fetch. A client that reads too slowly to keep up (more than 64 events behind) is disconnected the same way.

#### Deciding a held run

`POST /runs/{runId}/decision` takes `{"decision": "approved" | "rejected", "reviewer": "<name>",
"comment": "<text>"}`. `comment` is optional (up to 1000 characters, stored exactly as sent);
`reviewer` is required, up to 64 letters, digits or hyphens. `approved` makes the run `succeeded`
and `rejected` makes it `failed`; both set `finishedAt`, append an `approved` or `rejected` event
whose message is the reviewer, and show a `decision` (`decision`, `reviewer`, `comment`,
`decidedAt`) on `GET /runs/{runId}`. A decision is final and made exactly once: a run that is not
`awaiting_approval` gets `409` `run-not-awaiting-approval`, an unknown run `404`. If a request
times out after the control plane committed it, the retry gets `409`: read the run to learn the
outcome.

#### Cancelling a run

`POST /runs/{runId}/cancel` takes no body and cancels a `queued` or `running` run: it becomes
`cancelled`, loses its lease, gets a `finishedAt`, and gains a `cancelled` event whose message is
the authenticated client's name. A cancel is final and made once: a run that is not `queued` or
`running` gets `409` `run-not-cancellable` (a held run is rejected through its decision instead),
and an unknown run gets `404`. If a request times out after the control plane committed it, the
retry gets `409`: read the run. The worker stops at its next heartbeat or write.

#### Retrying a run

`POST /runs/{runId}/retry` takes no body and queues a new run with the `task`, `priority` and `tags` of a `succeeded`, `failed` or `cancelled` run. The new run's `retryOf` is the source id, and the source is unchanged. A run in any other status gets `409` `run-not-finished`, and an unknown run gets `404`. It accepts `Idempotency-Key` with the submit's rules: the same key for the same source returns `200` with the existing run, and a key used by a submit or by a retry of another run gets `422`. Without a key, every call creates a run.

`reviewer` is a label the authenticated client supplies; the API key identifies the client, not the person. Enum fields (`decision`, `priority`,
and the worker's `status` and event `kind`) accept only their documented strings, never numbers.

#### Errors

Every error is a Problem Details (RFC 9457) body whose `type` is stable. Branch on `type`, never
on `detail`:

| `type`                                               | Status | Meaning                                                                                                          |
| ---------------------------------------------------- | ------ | ---------------------------------------------------------------------------------------------------------------- |
| `urn:agent-runner:problem:unauthenticated`           | `401`  | No valid API key                                                                                                 |
| `urn:agent-runner:problem:forbidden`                 | `403`  | The key may not call this endpoint                                                                               |
| `urn:agent-runner:problem:validation-failed`         | `400`  | A path, query, header, or body value is invalid; `errors` lists each `field`                                     |
| `urn:agent-runner:problem:run-not-found`             | `404`  | No run has that id                                                                                               |
| `urn:agent-runner:problem:run-not-held`              | `409`  | The worker does not hold that run at that `attempt`                                                              |
| `urn:agent-runner:problem:run-not-awaiting-approval` | `409`  | A decision was sent for a run that is not in `awaiting_approval` (still running, or already decided)             |
| `urn:agent-runner:problem:run-not-finished`          | `409`  | A retry was sent for a run that is not succeeded, failed or cancelled                                            |
| `urn:agent-runner:problem:run-not-cancellable`       | `409`  | A cancel was sent for a run that is not `queued` or `running` (held, finished, or already cancelled)             |
| `urn:agent-runner:problem:idempotency-key-reused`    | `422`  | The `Idempotency-Key` was used for a different request (`task`, `priority` or `tags`, or a retry of another run) |
| `urn:agent-runner:problem:rate-limited`              | `429`  | The client submitted too often; `Retry-After` says when to retry                                                 |
| `urn:agent-runner:problem:payload-too-large`         | `413`  | The request body is larger than `agent-runner.limits.max-request-bytes`                                          |
| `urn:agent-runner:problem:length-required`           | `411`  | The request has a `Transfer-Encoding` (a chunked body); send a `Content-Length`                                  |
| `urn:agent-runner:problem:queue-full`                | `503`  | The queue is full; `Retry-After` says when to retry                                                              |
| `urn:agent-runner:problem:internal-error`            | `500`  | Anything else; the body carries no detail                                                                        |

Errors raised by the web layer itself for other reasons (a wrong method) keep the default
`about:blank` type; an unknown path under `/api/v1` answers `401` without a key and `403` with one.

#### API description

OpenAPI 3.1 is served at `/v3/api-docs`, with operations tagged `client` and `worker`. Swagger UI
is off unless `agent-runner.api-docs.ui-enabled` is `true` (then at `/swagger-ui.html`).

The same description is committed as `control-plane/openapi.json`, and the dashboard generates its
types from that file. A test fails when the API and the file disagree; after changing the API,
regenerate it and commit the diff:

```sh
cd control-plane
./gradlew integrationTest -PupdateOpenApi
```

#### Browser access (CORS)

Browsers may call `/api/v1/runs/**` (`GET` and `POST`) only from the origins listed in
`agent-runner.cors.allowed-origins`. The default is empty: no cross-origin access. Origins are
explicit (`http://localhost:5173`); a wildcard is rejected at startup. Worker paths are never open
to browsers.

### Worker

| Method & path                                      | Success       | Purpose                                                                                                                                                              |
| -------------------------------------------------- | ------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `POST /workers/{workerId}/claims?waitSeconds=N`    | `200` / `204` | Claim the next queued run, with a lease; waits up to `N` s for work                                                                                                  |
| `POST /workers/{workerId}/runs/{runId}/events`     | `201`         | Report a stage starting or completing, with its output and token usage                                                                                               |
| `POST /workers/{workerId}/runs/{runId}/completion` | `200`         | Complete the run as `succeeded` or `failed`, with an optional message and result; the run lands in `succeeded`, `failed` or `awaiting_approval` (see the gate below) |
| `POST /workers/{workerId}/runs/{runId}/heartbeat`  | `200`         | Renew the lease while work continues                                                                                                                                 |

`waitSeconds` is `0` to `30` (`400` outside that range) and defaults to `0`, a short poll. A claim
that finds no run waits for one: it returns `200` with the run as soon as one is queued, or `204`
once `N` seconds pass. A short poll's `204` carries `Retry-After` (`agent-runner.claim.retry-after`,
default `2s`); after a long poll no header is sent, because the wait already happened and the
worker should claim again at once. Postgres `LISTEN/NOTIFY` wakes waiting claims; see
[ADR 0001](adr/0001-long-poll-claims-over-listen-notify.md).

An event's `kind` is `stage_started` (the default) or `stage_completed`; any other value is a `400`.
Only `stage_completed` may carry `output` (a string) and `usage`
(`{model, inputTokens, outputTokens, cacheReadInputTokens, cacheCreationInputTokens}`: `model` up to
64 characters, all five required, counts `>= 0`). `output` and the completion's `result` are each
limited to 100,000 UTF-16 code units (a Java `String.length()`, not bytes). Completion also takes
an optional `message` (up to 256 characters), stored on the `completed` event. The NUL character
and unpaired surrogates are rejected in `output`, `result` and `message`. A `stage_completed`
retried after a timeout is stored twice; there is no deduplication yet.

A `succeeded` completion must carry `evaluation`: `{"passed": boolean, "score": number,
"reasons": [string]}`. `score` is `0` to `1` and is rounded half-even to 3 decimals before it is
gated and stored; `reasons` holds at most 10 strings of at most 500 UTF-16 code units each (empty
is fine, NUL and unpaired surrogates are rejected); `passed` and `score` are required. A `failed`
completion must not carry one. Either mistake is a `400`.

A run returns `evaluation` (`{"passed", "score", "reasons"}`, or `null` until a `succeeded`
completion carries one) on `GET /runs/{id}` only, never in the list or the stream. `reasons` is
model text: stored and returned as data, never interpreted, and kept out of logs and events.

The gate: a `succeeded` completion becomes `succeeded` only when `passed` is `true` and `score` is
at least `agent-runner.gate.min-score` (default `0.8`, up to 3 decimals). Otherwise the run waits
in `awaiting_approval` for a person: it is never claimed, has no lease, is never swept, and any
worker write to it gets `409`. The `completed` event is followed by a `gate_held` event whose
message is `passed=<bool> score=<s> min-score=<m>` (never the reasons). A changed `min-score`
applies to new completions only.

Every worker write (`events`, `completion`, `heartbeat`) carries the `attempt` the caller claimed
with; a run reclaimed after its lease lapsed, even by a worker reusing the same id, fences off the
old attempt with `409`. A lapsed lease is swept back to `queued` (or `failed`, at the attempt
limit) by a background job — see `agent-runner.lease.*` in `application.yaml`.

## Project structure

```
agent-runner/
  control-plane/      Java / Spring Boot — REST API, claim logic, Flyway migrations
  worker/             Python — claims and executes runs
  docker-compose.yml  Postgres
```

## Roadmap

Built in milestones, each triggered by the previous one breaking.

1. Control plane + worker + atomic claim — _done_
2. Heartbeats, lease expiry, requeue — _done_
3. Push-based claiming (long-poll, `LISTEN/NOTIFY`, backpressure) — _current_
4. Dashboard with live updates
5. Real LLM calls in the worker
6. Evaluation gates and human approval
7. Deployment, tracing, metrics
