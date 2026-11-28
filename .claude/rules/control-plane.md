---
paths:
  - "control-plane/**"
---

# Control plane conventions

Security and API design are built in, not bolted on (OWASP API Top 10 in mind). Examples below are
excerpts from the codebase; the named file is the reference to copy from.

## Layers and API

- **Layers:** controller (HTTP only) -> service (state rules) -> repository (SQL only). Errors go
  through the one `@RestControllerAdvice` (`GlobalExceptionHandler`). Controllers map service
  results to status codes and nothing else (`WorkerController`):

  ```java
  return runService.claimNext(workerId)
          .map((run) -> ResponseEntity.ok(RunResponse.from(run)))
          .orElseGet(() -> ResponseEntity.noContent().build());
  ```

- **Versioned paths** under `/api/v1`, split by caller: `/runs` for clients
  (`RunController`), `/workers/{workerId}/...` for workers (`WorkerController`), so authorization
  can attach per prefix later.
- **Explicit request/response records per endpoint** in `run/dto`. Never bind a body to a domain
  object or a `Map`. Responses convert with a static `from(...)` (`RunResponse.from(run)`).

  ```java
  public record RunCompletionRequest(@NotNull @Positive Integer attempt,
          @NotNull CompletionStatus status) {
  }
  ```

- **Validate at the boundary** with Bean Validation: lengths, patterns, allowlists. An enum is the
  allowlist: `CompletionStatus` accepts only `succeeded` / `failed`. Bodies use `@RequestBody
  @Valid`; path variables carry their own constraint, like the composed `@WorkerId`
  (`run/validation/WorkerId.java`: `@Pattern` + `@Size(max = 64)`):

  ```java
  public ResponseEntity<RunResponse> completeRun(
          @PathVariable @WorkerId String workerId,
          @PathVariable UUID runId,
          @RequestBody @Valid RunCompletionRequest request) {
  ```

- **Problem Details (RFC 9457) for every error.** Each domain exception gets one handler with a
  deliberate status (`RunNotFoundException` -> `404`, `RunNotHeldException` -> `409`). Validation
  failures add an `errors` list of `FieldViolation`. Anything else is a generic `500` that logs the
  exception and returns no detail:

  ```java
  @ExceptionHandler(Exception.class)
  public ProblemDetail handleUnexpected(final Exception exception) {
      log.error("Unhandled exception", exception);

      return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
              "An error occurred");
  }
  ```

  Never return stack traces, SQL, or exception text from outside our own exceptions. Use
  `HttpStatus.UNPROCESSABLE_CONTENT` for `422` (`UNPROCESSABLE_ENTITY` is deprecated in Spring 7).
- The claim is `POST`, never `PUT`: it is not idempotent.
- **New work is signalled in one place:** the `trg_runs_notify_queued` trigger (V8) runs
  `pg_notify` whenever a row becomes `QUEUED` (submit or requeue). Never notify from application code.
  `RunQueueListener` turns notifications into a `ClaimSignal` that wakes long-polling claims; a
  notification is a hint, so a lost one costs latency, never correctness.
- **Log ids, not payloads.**

## SQL and state

- **SQL lives in text blocks in the repository**, columns from the `RUN_COLUMNS` constant, values
  as named `:params`. No request value is ever concatenated into SQL; `.formatted(RUN_COLUMNS)`
  is fine because it is our own fixed fragment (`RunRepository.findById`):

  ```java
  var sql = """
          SELECT %s
          FROM runs
          WHERE id = :id
          """.formatted(RUN_COLUMNS);

  return client.sql(sql)
          .param("id", runUuid)
          .query(Run.class)
          .optional();
  ```

- **Ownership is checked inside the `UPDATE`'s `WHERE`**, never read-then-write. Zero rows changed
  means `409` (`RunRepository.updateStage`, `RunRepository.complete`, `RunRepository.heartbeat`):

  ```sql
  WHERE id = :runId
      AND worker_id = :workerId
      AND attempt = :attempt
      AND status = 'RUNNING'
  ```

- **`attempt` is the fencing token.** The claim increments it; every worker write carries the
  `attempt` it was given and matches on it. A worker whose lease expired, even if the same worker
  reclaims the run, holds a stale `attempt` and gets `409`, so it can never overwrite the new
  holder's work.
- **Multi-step writes that must be atomic are one statement**: a CTE (`UPDATE ... RETURNING` feeding
  `INSERT INTO run_events`) instead of a transaction around two calls (`RunRepository.complete`, `RunRepository.sweepExpiredLeases`).
- **Insert-or-return-existing** is `INSERT ... ON CONFLICT DO NOTHING RETURNING`, then, on zero
  rows, a read of the winning row. Never run that pair under `REPEATABLE READ` or `SERIALIZABLE`:
  the fallback read would use a snapshot taken before the winner committed and find nothing. Use
  the default `READ COMMITTED`.
- 404 vs 409 after a zero-row update is decided by `existsById` in `RunService.notHeldOrNotFound`,
  on the error path only.
- The claim picks a row with `FOR UPDATE SKIP LOCKED` inside the `UPDATE`'s subquery, so
  concurrent workers never block on or double-claim the same run (`RunRepository.claimNext`).
- The database stores enum constant names (UPPER_CASE) for `run_status` and `stage` — bind
  `stage.name()`, cast with `:status::run_status` where the column is a Postgres enum. The API shows
  lowercase via `@JsonValue` (`RunStatus`). `stage` is `NULL` until the first event (V3).
- Rows map with `.query(Run.class)`, no `RowMapper`.
- Dry-run new SQL in a rolled-back psql transaction before relying on it.

## Migrations

- One `V<n>__PascalCaseDescription.sql` per change; never edit one that has merged. State-machine
  rules the database can enforce are `CHECK` constraints (`V5`: a `RUNNING` run has a lease).
- **Parallel tickets that add migrations get their version numbers assigned in the issue**, and
  merge in version order. If the order changes, the later PR renames its file to the next free
  number before merging. No gaps.

## Configuration and policy

- Tunable policy (lease duration, sweep interval, max attempts) is a `@ConfigurationProperties`
  record under `agent-runner.*` (`LeaseProperties`). **Defaults live only in `application.yaml`**:
  the `@Scheduled` placeholder cannot see a Java-side default, so one source keeps them in step.
- The service reads policy from the properties and **passes values to the repository as
  parameters** (`leaseMillis`, `maxAttempts`); SQL never hard-codes a policy number.
- `@Scheduled` jobs set `initialDelayString` as well as `fixedDelayString`, so they do not run
  during startup before the application is ready.

## Style

- Formatter: `control-plane/eclipse-formatter.xml` — 100 columns, long method chains one call per
  line. It never joins lines and never touches SQL inside text blocks, so format those by hand.
- Constructor injection with `final` fields and `final` parameters; `var` for locals.
- Javadoc follows the comment rule in `CLAUDE.md`: only on complex methods, explaining *why* —
  the constraint, race, or decision behind the code. Never on getters, simple delegations, or
  obvious methods. A short `//` line above the method is enough when one sentence says it. The
  tone to match (`RunService`):

  ```java
  // Single statement, so no @Transactional: the ownership check and the write are one UPDATE.
  public Run complete(final UUID runId, final String workerId, final int attempt,
          final CompletionStatus status) {
  ```

- After a change, `./gradlew compileJava -q` must pass.
