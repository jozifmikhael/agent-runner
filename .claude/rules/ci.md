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
  has one. CI never uses `docker compose` — Testcontainers starts and discards its own Postgres.
- Cache dependencies through the setup actions (`cache: gradle`, `cache: pip`, `cache: npm`).
- Upload test reports with `actions/upload-artifact` under `if: failure()`.
- Never echo secrets; pass them through `env:` from `secrets.*` only to the step that needs them.
