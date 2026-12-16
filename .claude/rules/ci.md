---
paths:
  - ".github/**"
---

# CI and repository automation conventions

- **Least privilege.** Every workflow sets top-level `permissions: contents: read`; a job that needs
  more (CodeQL's `security-events: write`) asks for it on that job only.
- **Pin third-party actions to a full commit SHA**, with the version as a trailing comment
  (`uses: actions/checkout@<sha> # v5.0.0`). A tag can be repointed by whoever owns the action; a
  SHA cannot. Look SHAs up with `gh api repos/<owner>/<action>/commits/<tag> --jq .sha`.
- **No path filters on required workflows.** A required check that never runs stays pending forever
  and blocks the merge.
- **Job `name:`s are a contract.** The `develop` and `main` rulesets require checks by exact name;
  renaming a job means updating both rulesets in the same change
  (`gh api repos/{owner}/{repo}/rulesets/<id>`).
- **Linux runners.** Testcontainers needs a Docker daemon running Linux containers; `ubuntu-latest`
  has one. CI never uses `docker compose`: test suites get Postgres from Testcontainers, and a job
  that runs the built jar or the built control-plane image (the image with `--network host`) gets it
  from a job `services:` container with throwaway credentials in
  job `env:` (they are not secrets). The one exception is the compose smoke job, which runs
  `docker compose` because the compose file is what it tests; no other job may use it. Fixed fake test keys are the `TestApiKeys` fixtures, `ar_test-<holder>-key-not-a-secret` padded with `0` to the `ApiKeys` format; a new one is added to `TestApiKeys`, `application-test-keys.yaml`, `TestApiKeysTest`, `ApiAuthIT.ALL_KEYS` and the README key list together. They are throwaway credentials too: set them in job `env:` or let compose
  defaults apply; never in `secrets.*`.
- **Fail-on-match steps.** A step that fails on a match uses `if grep ...; then exit 1; fi` and first
  checks that the value it greps for is non-empty and that the file it greps exists and is non-empty (`test -s`), since grep's exit 2 on a missing file also passes the `if`.
- **Image scanning** runs the `aquasec/trivy` image against `docker save` tarballs, with no Docker
  socket, no token and no third-party action. The scan step runs offline (`--offline-scan`, updates skipped) against a cache filled by a separate download step, so a scan never passes on a database it did not load.
- **A job that starts a service waits on a readiness URL in a bounded loop** and, on failure, prints
  and uploads the service log (the contract job in `build-and-test.yml`). The failure step prints and uploads the log of each service container that exists, and skips one that was never started, so an earlier failure cannot stop it from printing the logs that do exist.
- **A required job must not pass by skipping.** Tests that skip without a prerequisite (a URL, a
  credential) fail instead when CI sets the matching flag (`CONTRACT_REQUIRED=1`).
- **A new required job is added to both rulesets** by the owner, or a session the owner runs, once
  it is green on its PR. The coordinator never edits rulesets; it lists the job in the *Owner inbox*.
- **Scripts in `.github/scripts/`** are typed, pass `ruff check` and `ruff format --check` with
  `--config worker/pyproject.toml` (the worker job runs both on them), fail on any input they cannot
  parse, and have a stdlib `unittest` fixture test of real tool output that their job runs first
  (`python3 -m unittest discover -s .github/scripts`).
- **A red job on a test the change does not touch is re-run once** before it counts as a failure.
  Red again, it is a flaky test: it gets its own `fix/` issue and PR, never a fix inside the
  unrelated PR.
- Cache dependencies through the setup actions (`cache: gradle`, `cache: pip`, `cache: npm`).
- Only `Control plane: build and test` writes the Gradle cache; every other `setup-java` job sets `cache-read-only: true`. A Gradle retry never adds `--refresh-dependencies`: it re-requests every cached artifact and turns a registry 429 into more 429s.
- The cache writer first resolves every configuration and the plugin classpath (`./gradlew -q --no-daemon dependencies buildEnvironment`); a job that shares a cache key with other jobs and does not resolve everything they read must not save that key.
- A CI script that retries a dependency registry after an error waits longer before each retry, and never passes a flag that re-fetches cached artifacts (Gradle `--refresh-dependencies`, `pip --no-cache-dir`, `npm --prefer-online`). A retry asks only for what is still missing.
- Upload test reports with `actions/upload-artifact` under `if: failure()`.
- Never echo secrets; pass them through `env:` from `secrets.*` only to the step that needs them.
- **Fake model in CI.** A job that runs the worker sets `AGENT_LLM: fake` in the `env:` of each step
  that runs worker code, as the worker and contract jobs in `build-and-test.yml` do. No job sets a
  model credential. A step that runs worker code, on the runner or in a container, sets `AGENT_LLM: fake` in its `env:`. A container that a check starts with no env (a refusal check) gets no `-e` for it, so the step still meets the rule.
- **Compose smoke job.** It sets `COMPOSE_FILE` in job `env:`, reads logs with `docker compose logs --no-color --no-log-prefix`, and validates with `docker compose config -q`, never plain `config`.
- **Bounded commands.** A step that runs a command which blocks while it succeeds, or could block under a deliberate break (a launcher, a server, a long-poll), wraps it in `timeout <s>` and treats exit `124` as a failure, so every break fails its own step within the job.
- **Background-service waits.** A background-service wait loop checks for the success signal before it checks for process exit, so a process that prints ready and then exits is reported by the step that tests the exit.
- **Detached children.** A step that runs a command which can spawn a long-lived or detached child (a launcher, a service) never captures it with `$(...)` or a pipe. It redirects the output to a file under `timeout`, reads the file afterwards, and on failure kills any child it may have left (`pkill -f '<pattern>'` in an `EXIT` trap).
- **One value, one place in a job.** A value that more than one step of a job reads (an image pin, a compose file list) is set once in the job's `env:`, with any comment explaining why it is pinned. Do not repeat it in each step's `env:`.
