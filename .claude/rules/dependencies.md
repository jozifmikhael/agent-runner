---
paths:
  - "control-plane/build.gradle*"
  - "control-plane/gradle/**"
  - "worker/requirements*.txt"
  - "worker/pyproject.toml"
  - "dashboard/package*.json"
  - "**/Dockerfile"
  - ".github/workflows/**"
  - ".github/dependabot.yml"
---

# Adding or upgrading a dependency

Every package, plugin, GitHub Action, and base image is code we run with our CI token and, later,
in production. Each one is decided on its own, and the decision is written down where reviewers see
it. Dependabot's routine bumps are covered by CI (below); this file is for any dependency an agent
or a person adds, or upgrades outside Dependabot.

## Who does what

- **Planner** names every new dependency in the issue's *Dependencies* section, with the answers to
  questions 1–3 below. A spec that needs one it has not vetted is not ready.
- **Implementer** adds only what the issue names. It runs the checks again for the exact version it
  pins, because the planner's research may be days old, and puts the **Dependencies** table (below)
  in the PR body. If the issue names nothing and the work seems to need a package, it stops and asks
  rather than adding one.
- **Reviewer** re-runs the vulnerability and release checks itself rather than trusting the table.
  A missing table, or a row that fails a check, is a blocking finding.

## The checks

1. **Is it needed?**
   - First choice is the standard library, or a dependency we already have, including what the
     Spring Boot BOM already manages.
   - Build our own when it fits in about 150 lines, sits in a file with its own tests, and is not
     security-critical.
   - Never hand-roll cryptography, TLS, password hashing, authentication protocols, or parsers for
     complex untrusted formats. Use the maintained library for those.
   - Write the answer as one sentence: what it does for us, and why our own version would be worse.
2. **Is this version safe today?**
   - Query OSV for the exact version, and record the result even when it is empty:
     `curl -s -d '{"package":{"name":"<name>","ecosystem":"<Maven|PyPI|npm>"},"version":"<v>"}' https://api.osv.dev/v1/query`
     Any advisory against that version fails the check, at any severity.
   - Read the project's security advisories and recent issues for a maintainer change, a compromised
     release, or a yanked or deprecated version.
   - The version must be at least **7 days old**. Most malicious releases are found and pulled within
     days. The release date is on the registry: `https://pypi.org/pypi/<name>/<v>/json` (`upload_time`),
     `https://registry.npmjs.org/<name>` (`time`), or Maven Central.
   - Check the name against typosquats: it must be the exact name the project's own README or docs
     install, and the registry's repository link must point at that project.
3. **What else it brings.**
   - **Licence.** Must be on the allowlist in `.github/workflows/dependency-review.yml`. Check the
     SPDX id GitHub's dependency graph reports as well as the registry's: they can differ, as the
     allowlist comment for `typing-extensions` shows.
   - **Maintenance.** A release in the last 12 months, more than one maintainer or an organisation
     behind it, and the OpenSSF Scorecard from `https://api.deps.dev/v3/projects/github.com%2F<owner>%2F<repo>`.
     A score under 5 needs a sentence on why it is still the right choice.
   - **Transitive footprint.** How many new packages it pulls in: `./gradlew dependencies`,
     `pip install --dry-run --report`, or `npm ls` after installing. Prefer the option that adds fewer.
   - **Install-time code.** npm `preinstall`/`postinstall` scripts, native builds, and Gradle plugins
     all run code at build time. Name any you find. The dashboard installs with `npm ci --ignore-scripts`.
   - **Network or cost.** It must not phone home, need an account or licence key, or have a paid tier
     we would rely on.
   - **Scope.** Is it runtime, or test and build only? Test-only still runs in CI with our token, so
     it gets the same checks.
   - **Exit.** Keep its use behind one small class or module, so swapping it out is a one-file change.

If OSV or deps.dev cannot be reached (the cloud sandbox's proxy may refuse them), use what can be
reached and name the source in the table:
- **Vulnerabilities:** PyPI's JSON API returns OSV data under `vulnerabilities`
  (`https://pypi.org/pypi/<name>/<v>/json`); `npm audit` against the lockfile; and GitHub's advisory
  database, which the coordinator searches with the GitHub MCP tools and passes in.
- **Release date and licence:** the registry, as above.
- **Scorecard:** if deps.dev is unreachable, record `n/a (unreachable)`. The CI Dependency Review
  shows it on the PR.

A source that could not be reached is never a reason to stop. CI's Dependency Review runs the
vulnerability and licence checks against GitHub's advisory database either way.

## Pinning

- Exact versions only: no ranges, no `latest`, no `^` or `~`. Java versions come from the Spring Boot
  BOM where it manages them. npm uses a committed `package-lock.json`.
- GitHub Actions are pinned to a full commit SHA, with the version tag in a comment. The repository
  settings refuse unpinned actions, and allow only GitHub-owned actions plus the named list.
- Docker base images are pinned by digest. For a Docker Official Image (e.g. `eclipse-temurin`),
  whose tags are rebuilt every few days, the 7-day rule applies to the upstream release (for
  example JDK 21.0.x), not to the re-pushed tag; record the digest's push date beside the pin. Any
  other image's digest must itself be at least 7 days old.
- The `aquasec/trivy` image is pinned by digest like any other image.

## The PR table

Every PR that adds or upgrades a dependency outside Dependabot carries this table in its body:

```markdown
## Dependencies

| Package@version | Scope | Needed because | OSV | Released | Licence | Scorecard | New transitive |
|---|---|---|---|---|---|---|---|
| `vitest@3.2.4` | test | test runner for Vite; no stdlib equivalent | none | 2026-06-12 | MIT | 7.1 | 31 |
```

## CI backstop (applies to every PR, Dependabot's included)

- Dependency Review fails on an advisory of any severity and on a licence outside the allowlist,
  and shows each new package's OpenSSF Scorecard.
- Dependency Review enforces `allow-licenses` plus the named single-package exceptions in
  `allow-dependencies-licenses`; an exception is added only by a standards PR with the reason
  recorded next to it.
- Dependabot waits 7 days after a release before proposing it (`cooldown` in `.github/dependabot.yml`).
  Security updates skip the wait.
