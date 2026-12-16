---
paths:
  - "control-plane/src/test/**"
  - "control-plane/src/integrationTest/**"
  - "worker/tests/**"
  - "dashboard/src/**/*.test.*"
  - "dashboard/e2e/**"
  - ".github/scripts/test_*.py"
  - "deploy/**/test_*.py"
---

# Testing conventions

## Layers, defined by what is real

| Layer | What is real | Proves | Where | Command |
|---|---|---|---|---|
| Unit | Only our code; no Docker, no network | Decisions and branches | `control-plane/src/test`, `worker/tests/unit`, `dashboard/src` (`*.test.ts[x]`) | `./gradlew test`, `pytest`, `npm test` |
| Unit (deploy) | Only our code; process, signal and socket calls are injected seams | Launcher decisions and branches | `deploy/desktop` (`test_*.py`) | `pytest -q ../deploy/desktop` from `worker/` |
| Slice | Spring MVC + our advice; service mocked | Status mapping, validation, error bodies | `control-plane/src/test` (`@WebMvcTest`) | `./gradlew test` |
| Integration | Our code plus **one** real dependency (Postgres via Testcontainers) | SQL, concurrency, wiring, serialization | `control-plane/src/integrationTest` (`*IT`) | `./gradlew integrationTest` |
| Contract | The worker's real HTTP helpers against a running control plane and Postgres | Paths, JSON fields, status codes the two sides agree on | `worker/tests/contract` | `CONTROL_PLANE_URL=... pytest tests/contract` |
| E2E | The dashboard in a real browser against a running control plane | Screens, the proxy to the control plane, live updates | `dashboard/e2e` (Playwright) | `npm run test:e2e` from `dashboard/` |

`./gradlew check` runs both Gradle suites; CI runs it on every PR. The E2E suite runs in its own CI
job. Plain `pytest` runs only `tests/unit` (`testpaths`); the contract suite runs in its own CI job.
Contract tests never depend on queue state: each submits its own run and claims until it gets
that run.

## Rules

1. Test at the **lowest layer that can catch the bug**. Every bug fix starts with a failing test there.
   Every guard on an untrusted value (type check, bound, fallback, tie-break) has a case that fails
   when the guard is removed, whether or not the spec names one; the planner names one case per
   guard in *Tests*. A test that scripts a failure also sets up the precondition that makes the
   failing call happen: its input names both the state that triggers the call and the scripted
   result. Before naming a break, trace the test's path with that one guard removed. If another
   guard still prevents the failure, assert the removed guard's own observable result (the state
   field it sets) instead of the end result.
2. Assert **behaviour through the public interface**, not which internal methods were called.
3. **Mock only at the edge** of the unit under test. Never replace Postgres with H2 or another fake
   database — the claim depends on Postgres locking semantics.
4. **Independent:** each test creates its own data; integration tests truncate the tables they use
   before each test; no order dependence; no shared mutable state.
5. **Deterministic:** never sleep and hope. Wait on a condition with a timeout; patch sleeps out of
   unit tests (`monkeypatch` in Python). A negative assertion ("X does not happen") first waits on a
   positive condition proving the code path ran (N attempts observed), or uses a patched clock;
   never a bare `wait(timeout)`. A wake-up test first waits until the waiter is parked (a waiter
   count, a latch), then triggers, then asserts a time bound well below the wait deadline.
   A recovery test first asserts the failed state, held deterministically (refuse the reconnect),
   then the recovery.
   A test of a race between a held response and another delivery sends the racing item through one
   path only, and waits until that delivery is visible before releasing the held response. Otherwise
   a second delivery after the release can satisfy an auto-retrying assertion (`toHaveCount`,
   `toBeVisible`) and pass against the bug. A race test repeats many rounds behind a start latch;
   its break is the unlocked version, and the PR records the round count needed to see it fail.
6. **Names state the behaviour** (`completingTwiceReturnsConflict`, `test_claim_returns_none_on_204`);
   arrange / act / assert visibly separate.
7. **Every test has been seen failing.** New behaviour is test-first. A test added after the code is
   proven by breaking the code once on purpose. The PR body carries a table with one row per new or
   changed test: `test | break | observed failure` (the assertion message or status you saw). Tests
   whose only change is an import path share one row that names each of them and says so, with no
   break. Slice tests that each send one invalid input and assert the field the 400 names
   (`errors[0].field`), and differ only in that input and field, may share one row per group,
   whether they are separate `@Test` methods or `@ParameterizedTest` cases. The row names every test
   it covers, and its one break fails each of them; the observed failure records the count
   (`9 of 9 failed`). A test in the group that the break did not fail is left out of that row and
   gets its own row with its own break. Apart from the import-path row, the renamed-identifier row,
   the slice-group rows, the credential-send row, the mock-routing row, the parameterized one-break
   row and the wiring-only row, each row covers exactly one test. The break table
   is complete in the PR body, with no pointers
   elsewhere. A reviewer blocks on the table only when a new or changed test has no row, its row's
   break could not fail it, or its observed failure was not seen (not run yet, a compile error or a
   missing symbol); any other slip in a row's format is a nit, fixed without another review round.
   - **Test** is the full method name, never abbreviated or elided with `...`.
   - **Observed failure** is the assertion message or status line copied from the run output
     (`Status expected:<400> but was:<200>`), never a summary such as "failed". A count is allowed
     only on a slice-group, credential-send, mock-routing, parameterized one-break or wiring-only
     row. A missing symbol or compile error is
     not a failure: break the behaviour instead.
   - A parameterized test gets one row per case, unless the cases form a slice group or one break
     fails every case with the same copied line; that row names each case id and records the count
     (`4 of 4 failed`). A changed test whose only change is routing a request
     around new mocks shares one row with one break, and the row records the count.
   - One break that cannot trip every assertion of a test gets one row per break.
   - A test that runs only in CI (E2E, contract against a live control plane) is broken in CI: push
     one throwaway commit per break, wait for that run to finish red, copy the failing line from its
     log, then push the revert. The workflow's `cancel-in-progress` cancels a run pushed over early,
     so wait for the red run first. A suite run locally against a live control plane marks its rows
     `(local)`.
   - A test you cannot run here (no Docker daemon, no browser) is broken in CI. "Not run yet" is not
     an observed failure.
   - A change to a test helper or test setup that only adds synchronisation (a wait on a condition
     per rule 5, no new or changed assertion about product behaviour) gets no row. The PR body
     instead quotes the failure it fixes: the full test name, the failing line copied from the run
     output, and the CI run link or commit where it was seen. A reviewer blocks only when that
     quote is missing or the fix sleeps instead of waiting on a condition. A test whose assertions
     also change in the same PR still gets its own row.
   - On a client-first ticket (a client sends a credential before the server checks it), the
     enforcing PR carries the credential-removal breaks.
   - A break must fail at an assertion of the named behaviour, not at a precondition wait or a
     precondition assertion (a check that the thing under test is present at all). For a negative
     assertion ('X is absent'), the break makes X present. A
     pure-configuration test may accept a context-start failure, quoting the exception line.
   - When a break makes the code under test raise (not a precondition wait in the test), the
     observed failure is the exception line copied from the run, never the assertion it would have
     reached.
   - A test renamed from the name the issue gives it is listed under the PR body's *Deviations*
     with the old and new names. A rename the issue orders is not a deviation.
   - A CI step that checks build output (a grep over `dist/`) gets a break row. The break may be
     run locally with the step's exact commands, marked `(local)`.
   - Tests whose only change is sending a credential that a new gate requires share one row naming
     each of them, with one break (the credential helper returns an unknown key) and the observed
     count (`4 of 4 failed`).
   - A contract or E2E test that the ticket's *Done when* names as its live check is broken in CI,
     by throwaway commit against the committed test unchanged, even when the suite also ran locally.
     `(local)` rows are only for tests
     the *Done when* does not name. Listing a break under *Deviations* does not replace it: a PR
     whose live-check row is `(local)` is blocked until the CI red run's failing line is quoted.
   - A break for an input check must replace the whole validation, not one `case` in it; where
     checks overlap, removing one still passes.
   - When a break makes an earlier case in the same step fail first, the break is narrowed until
     only the named case's input gets past the guard. A row whose observed failure is another case's
     line does not count for the named case.
   - A break a spec names for a configuration line (Dockerfile, nginx, workflow) must change
     something the check observes. Where the planner has not run it, the spec marks it
     `(unverified)`. An implementer whose named break stays green replaces it with one that fails,
     and lists both under *Deviations*.
   - If a break run fails before the step under test, re-run it, and link only the run whose log
     shows the named case failing. Say in the PR body which rows were re-run and why.
   - Tests or CI steps whose only change is a renamed identifier (import path, image tag, file path)
     or the command that produces the same artifact share one row that names each of them, with no
     break.
   - Commit the real change before making a break, so `git checkout -- <file>` restores it and
     cannot discard uncommitted work. A new, untracked file cannot be restored that way and keeps
     the break: a throwaway main-code class (a filter or bean that injects the fault) is never
     committed, and its row says so.
   - Confirm `npm run build` succeeded before an E2E break run: a break that fails `tsc` leaves a
     stale `dist` that the E2E run serves.
   - A copied failure line that contains an API key (`ar_` + 43 characters) or a key's SHA-256
     replaces each value with `ar_<43 chars>` or `<64 hex>`; the rest of the line is copied
     verbatim, and the PR body says which values were redacted.
   - The Gradle console prints only `AssertionError at File.java:N`; copy the observed failure from
     `build/test-results/<task>/*.xml`.
   - Tests whose only change is supplying a bean or property the production wiring now requires (an
     `@Import` entry, a test property), with no assertion changed, share one row naming the class,
     with one break (remove the addition) and the observed count and context-load exception line.
   - A config break that fails only a shared precondition (every IT fails at the same scrape status
     check) may be omitted when a separate break covers each test.
   - A row records a failure seen in its own test. A break listed for another test does not count,
     even when it would also fail this one; run it against this test and copy this test's failing
     line.
   - A green CI run meets the live check, never its break rows: each break on a live-check test
     still needs its own red throwaway-commit run, even when the CI job is green and the suite ran
     locally.
   - A throwaway CI break needs the PR open, because `build-and-test.yml` runs only on
     `pull_request` and on pushes to `develop`/`main`. An implementer that cannot open the PR pushes
     the branch and returns with each break as a patch file (`implementer.md`); the coordinator
     opens the PR, then pushes each break commit and its revert, and quotes the failing line.
   - A break whose run hangs (killed by a timeout) has not been seen failing. Bound the wait in the
     test so the break fails at an assertion, and run each break with `-k <test>` so another test's
     hang cannot stand in for it.
   - The break is the smallest edit that removes the behaviour the test names (delete the guard, the
     branch or the call). A break that also adds behaviour so the test can see the removal does not
     count. If the plain removal leaves the test passing, strengthen the test until it fails.
   - A test whose own body is unchanged is not a changed test, even when a shared fixture or
     constant it uses changes its declaration; only tests whose body changes get a row.
   - A break must compile and reach the test. Where the plain revert fails the build (an unused
     symbol under `noUnusedLocals`), use an equivalent that still compiles (`newestKnown(stored,
     undefined)`). A red run that failed at the build step is not the observed failure.
8. **Assert exact values.** Compare the exact text or value a user or caller sees
   (`toBe('Request failed (HTTP 400)')`, `isEqualTo(0.813)`), never `toBeTruthy` or a fragment
   that a wrong result could still contain. A `findByText` or `getByText` with the full string is an exact assertion; `toBeTruthy` on anything else is not. Where the right behaviour and its nearest wrong
   alternative differ (a number for an enum, `true` for `1`, a score that rounds differently), send
   the wrong one too and assert the right result.
   A character-range validator is tested at each bound it enforces, each with an input whose only
   invalid character is the nearest rejected one there (for 0x21-0x7E: a space, and `\x7f`). A test
   that pins one sentence of a model prompt may assert that the sentence is in the text, provided
   another test asserts the whole prompt equals its constant.
9. Integration test classes end in `IT` and import the one shared container configuration; never
   start a second Postgres container per class. The shared container's `stop()` is a no-op; a test
   that starts and closes its own application context must not stop the shared Postgres.
10. Integration-test settings (short leases, fast sweeps) go in
   `control-plane/src/integrationTest/resources/config/application.yaml`, which Spring layers over the
   main `application.yaml`. Never copy the main file into a test resource folder.
   In-memory per-key state that the cached IT context shares across classes (a rate limiter's
   buckets) is set out of reach in the IT `application.yaml`; only the IT class that tests it
   overrides it, in `@SpringBootTest(properties = …)`, and that class has exactly one method that
   consumes the state.
11. **Any fan-out to many clients has a test in which one client blocks**, asserting the others still
    receive within a bound and that a keep-alive tick returns within a bound. Bound a possible hang
    with `@Timeout` so the test fails instead of never finishing.
12. A unit test never sends a signal or `taskkill` to a pid it did not spawn; process killing is an
    injected seam.

## Tools

- Java: JUnit 5, AssertJ, Mockito (`mock`, `when`), `@WebMvcTest` + `@MockitoBean` + `MockMvcTester`
  for slices, `@SpringBootTest(webEnvironment = RANDOM_PORT)` + `RestTestClient` for HTTP-level ITs.
  Management-port ITs inject `@LocalManagementPort` and use `RestTestClient.bindToServer()`.
  Spring Boot 4 moved slice annotations to `org.springframework.boot.webmvc.test.autoconfigure`;
  `@MockBean` and `TestRestTemplate` are gone. `MockHttpServletResponse` accepts headers after the
  response is committed, so a requirement that a header be set before the body is written
  (`Retry-After`, `Connection: close`) is asserted against a real server (an `*IT` with
  `RANDOM_PORT`, or a contract test), not only in a unit test.
- Testcontainers 2.x (from the Boot 4 BOM): modules are `org.testcontainers:testcontainers-<name>`
  and the Postgres class is `org.testcontainers.postgresql.PostgreSQLContainer` (not generic). The old
  `org.testcontainers.containers.PostgreSQLContainer` is deprecated.
- The shared container is a static singleton started once per JVM, so ITs with different
  `@SpringBootTest` settings (and therefore different cached contexts) still share one Postgres.
- Outcome names used by more than one contract file live in `worker/tests/contract/conftest.py`;
  tests import them, never redefine them.
- Postgres: `ALTER DATABASE ... ALLOW_CONNECTIONS false` is issued from the `postgres` database,
  never from the database being disabled.
- Python: pytest, `responses` (fake the control plane at the transport layer so the request code
  really runs), `caplog`, `monkeypatch`. A test that expects `main` to stop before claiming patches
  `worker.run_loop` to `pytest.fail`.
- A test that expects a background thread to end by itself (the heartbeat after a `409`) calls
  `thread.join(timeout=...)` and asserts `not thread.is_alive()` before any call that stops it
  (`stop_heartbeat`), so the stop cannot hide a thread that kept running.
- A unit test that reads a Micrometer gauge keeps the object that holds the gauge's state in a test
  field: `Gauge.builder(name, obj, fn)` references `obj` weakly, and a collected object reads `NaN`.
- A test that starts its own application with different logging settings first calls
  `LoggingSystem.get(classLoader).cleanUp()`, because Boot skips a second logging initialisation in
  one JVM; later classes may then log in that format, so log assertions match on message text, never
  on line layout.
- A test for line-ending or BOM handling passes the raw string, or reads the file in binary mode, so
  that Python's newline translation cannot hide the case under test.
