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
  allowlist: `CompletionStatus` accepts only `succeeded` / `failed`. That holds only because
  `fail-on-numbers-for-enums: true` (`application.yaml`) refuses a number, which would otherwise map
  to the first constant. Every new request enum gets a slice test that sends a number and a quoted
  index and expects `400 validation-failed` (`RunControllerTest.numericDecisionReturnsBadRequest` and
  `quotedIndexDecisionReturnsBadRequest`). Bodies use `@RequestBody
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

      return problem(HttpStatus.INTERNAL_SERVER_ERROR, ProblemType.INTERNAL_ERROR,
              "An error occurred");
  }

  private static ProblemDetail problem(final HttpStatus status, final ProblemType type,
          final String detail) {
      return type.applyTo(ProblemDetail.forStatusAndDetail(status, detail));
  }
  ```

  Never return stack traces, SQL, or exception text from outside our own exceptions. Use
  `HttpStatus.UNPROCESSABLE_CONTENT` for `422` (`UNPROCESSABLE_ENTITY` is deprecated in Spring 7).
- **Every Problem Details body carries a stable `type`**, `urn:agent-runner:problem:<slug>`, owned by
  the `ProblemType` enum; clients branch on `type`, never on `detail`. A new domain exception gets its
  handler, its `ProblemType` value, and its `@ApiResponse` in `ProblemResponses` in the same change.
  Framework `400`s (unreadable body, wrong parameter type) are `validation-failed`; other framework
  statuses keep `about:blank`.
- The claim is `POST`, never `PUT`: it is not idempotent.
- **Change signals come from database triggers, never from application code**, so every writer is
  covered: `trg_runs_notify_queued` (`run_queued`, wakes claims), `run_changed` and
  `run_event_appended` (feed the live stream). `run_changed` fires only for columns a client shows
  (`UPDATE OF ... WHEN ... IS DISTINCT FROM`), so a heartbeat sends nothing. `RunNotificationListener`
  is the one listener, dispatching by channel name. A notification is a hint (`run_changed` and
  `run_event_appended` carry the row id; `run_queued` carries nothing): a lost
  one costs latency, never correctness, nothing is replayed, and clients re-fetch after a reconnect.
- **No blocking client I/O on a shared thread.** The notification listener, the `@Scheduled` thread
  (one thread runs every fixed-delay task, the lease sweep included) and any fan-out dispatcher never
  write to a client socket. Each streaming client gets its own bounded outbox drained by its own
  thread (`RunStreamBroadcaster`); shared threads only `offer`. On overflow, drop and complete that
  client, off the calling thread.
- **Log ids, not payloads.**
- **Every `/api/v1` request body carries `Content-Length`:** `RequestSizeLimitFilter` answers 411 to
  any `Transfer-Encoding`. A Java client built on `RestClient` calls `bufferContent((uri, method) ->
  true)`; `RestTestClient` already does.
- **A servlet filter that reads or rejects a request body** registers before Boot's
  `FormContentFilter` (`OrderedFormContentFilter.DEFAULT_ORDER`) and for every path. A filter that
  matches a path uses `PathPatternRequestMatcher`, never a string compare of `getRequestURI()`, so
  it matches what security and MVC match.

## SQL and state

- **List endpoints page by keyset, never `OFFSET`**: `ORDER BY created_at DESC, id DESC` with a row
  comparison `(created_at, id) < (:createdAt, :id)`, one index on exactly those columns, and `limit + 1`
  rows fetched to know whether a next page exists. The cursor is opaque base64url, decoded in one place
  (`RunCursor.decode`) and validated for range as well as syntax: a value Postgres cannot store or
  compare exactly (outside years 1-9999, finer than a microsecond) is `400 validation-failed`, never
  `500`. Record an `EXPLAIN` on realistic row counts in the PR. A filter on a rare value may need its
  own `(column, created_at, id)` index; check the plan before assuming. A partial index
  (`WHERE status = ...`) is skipped when status is a bound `:param` (generic plans), so a filter by
  requested status gets a full `(status, created_at, id)` index (`V12__AddRunEvaluation.sql`), and the
  PR records the `EXPLAIN` that uses it.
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
- A Boot property named in a spec or in `application.yaml` is checked against the 4.2 jar's
  `META-INF/spring-configuration-metadata.json`; a property with `deprecation.level: error` is
  replaced by its `replacement`, and the spec says whether the replacement has the same effect.
- A command that prints a secret (a generated API key) runs as a plain `java` process, never as a
  Gradle task. Gradle copies task output into
  `$GRADLE_USER_HOME/daemon/<version>/daemon-<pid>.out.log`, even with `--no-daemon`.

## API contract (OpenAPI)

- `control-plane/openapi.json` is the committed API contract, generated from the controllers
  (springdoc) with sorted keys. Changing a controller, DTO, `ProblemType` or tag changes the document:
  regenerate with `./gradlew integrationTest -PupdateOpenApi`, run `npm run gen:api` in `dashboard/`,
  and commit both `openapi.json` and `dashboard/src/api/schema.ts`. `OpenApiDriftIT` fails on
  drift and says how. The dashboard generates its types from this file.
- Every operation has a `client` or `worker` tag, its success response, and its error responses.
- Swagger UI stays off unless `agent-runner.api-docs.ui-enabled` is true.
- CORS is an explicit origin allowlist (`agent-runner.cors.allowed-origins`), never a wildcard, and
  covers `/api/v1/runs/**` only: workers are never called from a browser.
  The dashboard proxy adds the client key on the server side, so for a browser the key acts like a
  cookie. CSRF protection on `/api/v1` is CORS refusing a foreign `Origin` on the actual request,
  not only on the preflight. Every path a browser may call sits under
  `CorsConfig.CLIENT_API_PATTERN`, and a slice test sends a real cross-origin `POST` with a valid
  client key and expects `403`.
- CSRF stays off only while the API has no ambient credential (cookie, session, HTTP Basic); adding
  one turns CSRF on in the same change, and removes any CodeQL suppression of the CSRF query.
- Boot 4's `@WebMvcTest` includes Spring Security only with `spring-boot-security-test`, so a slice
  that needs the chain imports `SecurityConfig` (`@EnableWebSecurity`) and its beans; with a
  separate management port, `EndpointRequest` matches only on that port, so API-port paths fall to
  the catch-all chain.

## Metrics

- Every custom meter is declared in one class per area (e.g. `run/metrics/RunMetrics`), with each
  name and tag key as a constant there. Names are `agent_runner.<area>.<thing>` in Micrometer form.
  Every tag value comes from a fixed set. A value a worker or client supplies becomes a tag only
  through a bounded sanitiser like `ModelTag` (pattern plus a cap on distinct values, the rest
  `other`). No meter carries a run id, worker id, client name, task or idempotency key. A gauge
  whose value needs the database is refreshed by a `@Scheduled` job, never computed on scrape.

## Style

- Formatter: `control-plane/eclipse-formatter.xml` — 100 columns, long method chains one call per
  line. It never joins lines and never touches SQL inside text blocks, so format those by hand.
- Constructor injection with `final` fields and `final` parameters; `var` for locals.
- Import types. No fully-qualified class names in code, tests included.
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
