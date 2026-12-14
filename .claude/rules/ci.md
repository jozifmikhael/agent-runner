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
  `docker compose` because the compose file is what it tests; no other job may use it. Fixed fake
  test keys (`test-key-...`) are throwaway credentials too: set them in job `env:` or let compose
  defaults apply; never in `secrets.*`.
- **Fail-on-match steps.** A step that fails on a match uses `if grep ...; then exit 1; fi` and first
  checks the value it greps for is non-empty, so an empty value cannot pass the check.
- **Image scanning** runs the `aquasec/trivy` image against `docker save` tarballs, with no Docker
  socket, no token and no third-party action.
- **A job that starts a service waits on a readiness URL in a bounded loop** and, on failure, prints
  and uploads the service log (the contract job in `build-and-test.yml`).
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
- Upload test reports with `actions/upload-artifact` under `if: failure()`.
- Never echo secrets; pass them through `env:` from `secrets.*` only to the step that needs them.
- **Fake model in CI.** A job that runs the worker sets `AGENT_LLM: fake` in the `env:` of each step
  that runs worker code, as the worker and contract jobs in `build-and-test.yml` do. No job sets a
  model credential.
