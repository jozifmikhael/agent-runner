# agent-runner

A distributed agent execution platform. A control plane owns run state and hands tasks to a fleet
of workers; workers execute an agent loop and report progress back over HTTP.

## Architecture

| Component | Stack | Responsibility |
|---|---|---|
| **Control plane** (`control-plane/`) | Java 21, Spring Boot 4.1, Postgres | Owns all run state; hands out work via an atomic claim |
| **Worker** (`worker/`) | Python | Claims a run, executes stages, reports back over HTTP |
| **Postgres** | Docker Compose | Current state and append-only event history; schema owned by Flyway |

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

## API

All paths are under `/api/v1`. Client endpoints manage runs; worker endpoints claim and report.
Errors use Problem Details (RFC 9457).

### Client

| Method & path | Success | Purpose |
|---|---|---|
| `POST /runs` | `201` + `Location` | Submit a task |
| `GET /runs/{runId}` | `200` | Read a run with its event history |

`POST /runs` answers `503` Problem Details with `Retry-After` once `agent-runner.queue.max-depth`
runs (default `1000`) are `queued`. The limit is approximate: concurrent submits can overshoot it by
the number of requests in flight. A retry with an existing `Idempotency-Key` is answered (`200`, or
`422` for a different `task`) before the limit is checked, so it returns the original run even when
the queue is full, except in the narrow window where the original submission has not yet committed.

`POST /runs` accepts an optional `Idempotency-Key` header (1-128 characters of letters, digits,
underscore, or hyphen) so a client can safely retry after a timeout without creating a second run:

- First request with a key: creates the run, `201` + `Location`.
- Same key, same `task`: `200` with the existing run and the same `Location`; no new row.
- Same key, a different `task`: `422` Problem Details.
- No key: unchanged behaviour.

Keys never expire yet.

### Worker

| Method & path | Success | Purpose |
|---|---|---|
| `POST /workers/{workerId}/claims?waitSeconds=N` | `200` / `204` | Claim the next queued run, with a lease; waits up to `N` s for work |
| `POST /workers/{workerId}/runs/{runId}/events` | `201` | Report progress on a stage |
| `POST /workers/{workerId}/runs/{runId}/completion` | `200` | Set the terminal status |
| `POST /workers/{workerId}/runs/{runId}/heartbeat` | `200` | Renew the lease while work continues |

`waitSeconds` is `0` to `30` (`400` outside that range) and defaults to `0`, a short poll. A claim
that finds no run waits for one: it returns `200` with the run as soon as one is queued, or `204`
once `N` seconds pass. A short poll's `204` carries `Retry-After` (`agent-runner.claim.retry-after`,
default `2s`); after a long poll no header is sent, because the wait already happened and the
worker should claim again at once. Postgres `LISTEN/NOTIFY` wakes waiting claims; see
[ADR 0001](adr/0001-long-poll-claims-over-listen-notify.md).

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

1. Control plane + worker + atomic claim — *done*
2. Heartbeats, lease expiry, requeue — *done*
3. Push-based claiming (long-poll, `LISTEN/NOTIFY`, backpressure) — *current*
4. Dashboard with live updates
5. Real LLM calls in the worker
6. Evaluation gates and human approval
7. Deployment, tracing, metrics
