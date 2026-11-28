# 0001. Long-poll claims woken by Postgres LISTEN/NOTIFY

Status: accepted

## Context

Idle workers polled `POST /workers/{workerId}/claims` every 2 s: wasted requests while the queue
is empty, and up to 2 s of latency when a run arrives. We want a claim that waits for work, and a
queue that pushes back when it is full. The obvious alternative is a message broker.

## Decision

A claim may wait up to 30 s (`waitSeconds`). A trigger on `runs` calls
`pg_notify('run_queued')` whenever a row becomes `QUEUED` (a submit or a lease-expiry requeue). One
dedicated connection per control plane `LISTEN`s and wakes every waiting claim; each retries the
claim and the losers wait again. Submits are rejected with `503` and `Retry-After` once
`agent-runner.queue.max-depth` runs are queued.

Not a broker, because:

- Workers speak only HTTP to the control plane. A broker would break that, or sit behind the
  control plane re-serving what Postgres already serves.
- `runs` stays the single source of truth. A broker adds a dual write (needing an outbox) and a
  second system to keep consistent with lease expiry.
- The claim keeps `FOR UPDATE SKIP LOCKED` and its exactly-once guarantee. `NOTIFY` is only a
  wake-up hint, so a lost notification costs latency, never correctness.

## Consequences

- Idle workers cost one parked request each (virtual threads), not a request every 2 s.
- The listener connection is outside the pool and reconnects with backoff; after a reconnect it
  wakes all waiters, since notifications sent while it was down are gone.
- Every waiter wakes on every notification (a thundering herd); the cost is one cheap `SKIP LOCKED`
  claim per waiter.
- The queue limit is approximate under concurrent submits (count, then insert).
- `NOTIFY` is not delivered to a connection that is not listening, and is lost if Postgres
  restarts: waiters then fall back to their deadline.

## Revisit when

Several control planes and thousands of workers make one listener connection per instance, or the
notification fan-out, the bottleneck; or runs need routing or priorities.
