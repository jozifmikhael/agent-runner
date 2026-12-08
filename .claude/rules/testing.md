---
paths:
  - "control-plane/src/test/**"
  - "control-plane/src/integrationTest/**"
  - "worker/tests/**"
  - "dashboard/src/**/*.test.*"
  - "dashboard/e2e/**"
---

# Testing conventions

## Layers, defined by what is real

| Layer | What is real | Proves | Where | Command |
|---|---|---|---|---|
| Unit | Only our code; no Docker, no network | Decisions and branches | `control-plane/src/test`, `worker/tests/unit`, `dashboard/src` (`*.test.ts[x]`) | `./gradlew test`, `pytest`, `npm test` |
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
   gets its own row with its own break. Apart from that row, a row may cover several tests only if
   it names each one and every named test failed on that row's break. The break table is complete
   in the PR body, with no pointers elsewhere. A test that runs only in CI (E2E, contract against a
   live control plane) is broken in CI: push one throwaway commit per break, wait for that run to
   finish red, copy the failing assertion from its log into the table, then push the revert. A test
   you cannot run in your environment (no Docker or browser) is broken in CI, and
   `cancel-in-progress` cancels a run if you push the revert early. "Not run yet" is not an
   observed failure.
8. Integration test classes end in `IT` and import the one shared container configuration; never
   start a second Postgres container per class.
9. Integration-test settings (short leases, fast sweeps) go in
   `control-plane/src/integrationTest/resources/config/application.yaml`, which Spring layers over the
   main `application.yaml`. Never copy the main file into a test resource folder.
10. **Any fan-out to many clients has a test in which one client blocks**, asserting the others still
    receive within a bound and that a keep-alive tick returns within a bound. Bound a possible hang
    with `@Timeout` so the test fails instead of never finishing.

## Tools

- Java: JUnit 5, AssertJ, Mockito (`mock`, `when`), `@WebMvcTest` + `@MockitoBean` + `MockMvcTester`
  for slices, `@SpringBootTest(webEnvironment = RANDOM_PORT)` + `RestTestClient` for HTTP-level ITs.
  Spring Boot 4 moved slice annotations to `org.springframework.boot.webmvc.test.autoconfigure`;
  `@MockBean` and `TestRestTemplate` are gone.
- Testcontainers 2.x (from the Boot 4 BOM): modules are `org.testcontainers:testcontainers-<name>`
  and the Postgres class is `org.testcontainers.postgresql.PostgreSQLContainer` (not generic). The old
  `org.testcontainers.containers.PostgreSQLContainer` is deprecated.
- The shared container is a static singleton started once per JVM, so ITs with different
  `@SpringBootTest` settings (and therefore different cached contexts) still share one Postgres.
- Python: pytest, `responses` (fake the control plane at the transport layer so the request code
  really runs), `caplog`, `monkeypatch`.
