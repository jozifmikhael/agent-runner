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
  in the PR body. If the issue names nothing and the work seems to need a package, it stops and
  reports the package back rather than adding one; the coordinator has it vetted and adds it to the
  issue, then dispatches again.
- **Reviewer** re-runs the vulnerability and release checks itself rather than trusting the table.
  A missing table, or a row that fails a check, is a blocking finding. A vulnerability source
  recorded as unreachable is not a failure, because the CI jobs below are the vulnerability gate.
  Release date and licence have no CI gate for Maven: they are always recorded, and a missing one
  is a failure. On a Dependabot PR, which has no issue and no PR table, the reviewer runs checks 2
  and
  3 for each bumped version and posts the **Dependencies** table in its review comment; the missing
  issue and PR table are not findings.
- **Coordinator** never waits on a person for a dependency. A check that cannot run is recorded as
  unreachable; a check that fails is answered by *When a check fails*, below.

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
   - The version must be at least **7 days old**, measured from the registry upload time to the time
     of the review. Most malicious releases are found and pulled within
     days. The release date is on the registry: `https://pypi.org/pypi/<name>/<v>/json` (`upload_time`),
     `https://registry.npmjs.org/<name>` (`time`), or Maven Central.
   - Check the name against typosquats: it must be the exact name the project's own README or docs
     install, and the registry's repository link must point at that project.
3. **What else it brings.**
   - **Licence.** Must be on the allowlist in `.github/workflows/dependency-review.yml`. Check the
     SPDX id GitHub's dependency graph reports as well as the registry's: they can differ, as the
     allowlist comment for `typing-extensions` shows. Before pinning, check each transitive
     package's licence as GitHub's dependency graph reports it (e.g. `protobuf` reports
     `BSD-3-Clause AND LicenseRef-scancode-protobuf`), not only the registry's; Dependency Review
     only reports a mismatch after the push. For a Docker base image, the licence check
     covers the software the image is pulled for (the JDK, Python, Node, nginx, Postgres, ...), not
     the distribution's OS packages, because our images are built and run locally and never
     published. Publishing an image reopens this rule. Record that licence in the table, and record
     vulnerabilities as `CI (Trivy, step 8)`: the `Images: build and smoke test` job fails on any
     fixable critical in the built image, and that job's result on the PR is the check.
   - **Maintenance.** A release in the last 12 months, more than one maintainer or an organisation
     behind it, and the OpenSSF Scorecard from `https://api.deps.dev/v3/projects/github.com%2F<owner>%2F<repo>`.
     A score under 5 needs a sentence on why it is still the right choice.
   - **Transitive footprint.** How many new packages it pulls in: `./gradlew dependencies`,
     `pip install --dry-run --report`, or `npm ls` after installing. Prefer the option that adds
     fewer. Run `pip install --dry-run --report` in an empty venv or with `--ignore-installed`; in a
     venv that already has the packages it reports nothing. For a Docker base image, the footprint
     is its OS package count (`apk info | wc -l`, `dpkg-query -W | wc -l`). Pick the smallest
     variant of the image (`-slim`, `-alpine-slim`, `-jre`) that has every binary the Dockerfile,
     entrypoint and `HEALTHCHECK` use, and record the count of the next larger variant beside it.
   - **Install-time code.** npm `preinstall`/`postinstall` scripts, native builds, and Gradle plugins
     all run code at build time. Name any you find. The dashboard installs with `npm ci --ignore-scripts`.
   - **Network or cost.** It must not phone home, need an account or licence key, or have a paid tier
     we would rely on.
   - **Scope.** Is it runtime, or test and build only? Test-only still runs in CI with our token, so
     it gets the same checks.
   - **Exit.** Keep its use behind one small class or module, so swapping it out is a one-file change.

A new reference to an image or package already in the repo (same name and major) is an existing
dependency: record it as `existing (<where>)`, and *Pinning* applies; checks 1–3 do not.

If OSV or deps.dev cannot be reached (the cloud sandbox's proxy refuses them, and the GitHub
advisory endpoint is outside its token's scope), use what can be reached and name the source in the
table:
- **Vulnerabilities:** PyPI's JSON API returns OSV data under `vulnerabilities`
  (`https://pypi.org/pypi/<name>/<v>/json`); `npm audit` against the lockfile. For **Maven** there is
  no reachable source in the sandbox: record `CI (Java OSV)` and let the PR's
  `Dependency Review: Java (OSV)` job be the check.
- **Release date:** the registry, as above. For Maven, the `Last-Modified` header of the artifact's
  POM on Maven Central (`curl -sI https://repo1.maven.org/maven2/<group/as/path>/<artifact>/<v>/<artifact>-<v>.pom`),
  reachable wherever the build runs; a failed fetch is retried once, not recorded as unreachable.
- **Licence:** the registry, or the POM's `<licenses>` for Maven (a parent POM's when the artifact's
  own has none).
- **Scorecard:** if deps.dev is unreachable, record `n/a (unreachable)`. The CI Dependency Review
  shows it on the PR.

A vulnerability source that could not be reached is never a reason to stop or to label an item
`agent:blocked`. The CI jobs below run the vulnerability checks on every PR, whatever the sandbox
could reach.

## When a check fails

Take the first of these that works, record what was chosen and why in the issue's *Dependencies*
section, and carry on. None of them waits for a person.

1. **An advisory, or a version under 7 days old:** pin the newest version that passes every check.
   For a BOM-managed Java package, that is the newest patch the BOM line allows, set with the
   dependency-management `ext` property or an explicit version with a comment naming the advisory.
   For a package on the build's plugin classpath, which the BOM does not manage, add `buildscript {
   dependencies { constraints { classpath("<group>:<artifact>:<version>") { because("<advisory>") }
   } } }` above `plugins {}`, with a comment naming the plugin that brings it. 'Newest' means the
   newest on the registry that passes every check; matching a version another configuration resolves
   is not a reason to pin an older one.
2. **No version passes, or the package fails on maintenance, footprint, cost or install-time code:**
   use an alternative package that passes, or build our own under the 150-line rule in check 1.
3. **A licence outside the allowlist:** only the licences in this table may get an exception, and
   only for the kind of package named. A standards PR adds a single-package entry to
   `allow-dependencies-licenses` with the reason beside it, and the coordinator lists it in the
   *Owner inbox*. Any other licence, including `NOASSERTION`, an unknown licence, or none, goes to
   step 2: an alternative, or our own. The table itself grows only by a standards PR listed in the
   *Owner inbox*.

   | Licence id | Allowed for | Because |
   |---|---|---|
   | `Python-2.0.1` | any package | GitHub's spelling of the PSF licence, already allowed as `PSF-2.0` |
   | `CC-BY-4.0` | data-only packages (no executable code, e.g. `caniuse-lite`) | attribution-only licence on data we ship unmodified |
   | `GPL-2.0-only WITH Classpath-exception-2.0` | JDK base images (e.g. eclipse-temurin) | every OpenJDK build carries it, the classpath exception leaves the programs it runs unaffected, and the image is never distributed |
4. **Nothing above works:** the coordinator asks the `planner` for a decision (see
   `.claude/agents/coordinator.md`, *Unblock*) on scoping the feature down so it needs no new
   package, and records it on the issue.

## Pinning

- Exact versions only: no ranges, no `latest`, no `^` or `~`. Java versions come from the Spring Boot
  BOM where it manages them. npm uses a committed `package-lock.json`.
- GitHub Actions are pinned to a full commit SHA, with the version tag in a comment. The repository
  settings refuse unpinned actions, and allow only GitHub-owned actions plus the named list.
  For a GitHub Action: confirm the pin with `git ls-remote https://github.com/<owner>/<repo>
  'refs/tags/<tag>*'`; the pinned SHA must equal the tag's commit (the `^{}` line for an annotated
  tag). Query OSV with ecosystem `GitHub Actions` and name `<owner>/<repo>`. Take the release date
  from the release's `published_at`; where that is unreachable, record the tagged commit's committer
  date and `(commit date)`. The licence is the `LICENSE` file at the tag.
- Packages released in lockstep that pin each other exactly (e.g. `httpx2` and `httpcore2`) are put
  in one Dependabot `groups` entry in `.github/dependabot.yml`, so they are proposed and upgraded in
  one PR.
- Docker base images and every `image:` a committed compose file pulls (not one it builds) are
  pinned by digest. For a Docker Official Image (e.g. `eclipse-temurin`),
  whose tags are rebuilt every few days, the 7-day rule applies to the upstream release (for
  example JDK 21.0.x), not to the re-pushed tag; record the digest's push date beside the pin. Any
  other image's digest must itself be at least 7 days old.
- The `aquasec/trivy` image is pinned by digest like any other image. Dependabot does not track it.
  When the coordinator proposes a milestone, it checks the Docker Hub tags for a newer release at
  least 7 days old and opens a `chore/` issue to bump the pin, with a Dependencies row.

## The PR table

Every PR that adds or upgrades a dependency outside Dependabot carries this table in its body:

```markdown
## Dependencies

| Package@version | Scope | Needed because | OSV | Released | Licence | Scorecard | New transitive |
|---|---|---|---|---|---|---|---|
| `vitest@3.2.4` | test | test runner for Vite; no stdlib equivalent | none | 2026-06-12 | MIT | 7.1 | 31 |
```

A package already on another configuration (e.g. a runtime transitive) that the PR declares directly
in a new configuration gets its own row with every column filled; it counts as named when the issue
lists it among the new transitives.

For a Docker base image, `Package@version` is `<image>:<tag>@<index digest>`, and two columns are
added: `Pushed` and `Size`. Every other column is kept.

When the coordinator adds or changes a pin on a Dependabot PR, it posts the **Dependencies** table
for every pin it touched as a PR comment, because it cannot edit a Dependabot PR body.

## CI backstop (applies to every PR, Dependabot's included)

- Dependency Review fails on an advisory of any severity and on a licence outside the allowlist,
  and shows each new package's OpenSSF Scorecard. It covers npm, PyPI and Actions only: GitHub's
  dependency graph does not read Gradle builds.
- `Dependency Review: Java (OSV)` (`.github/scripts/osv_maven_check.py`) resolves every Gradle
  configuration and the build's plugins, and checks each exact version against OSV. An advisory on a
  package the PR adds to a configuration, or changes, fails the job. An advisory on a package already
  on the base branch is a warning, and the coordinator opens a `fix/` issue to upgrade it, so an old
  dependency's new advisory is fixed without stopping unrelated work. The warning names the
  configurations that carry the version; the fix issue targets those configurations. `classpath` is
  the build's plugin classpath (`./gradlew buildEnvironment`). The job checks
  vulnerabilities only: no CI job checks a Maven licence or release date, so the reviewer reads each
  added Maven artifact's POM and blocks on a licence outside the allowlist or a version under 7 days
  old.
- Dependency Review enforces `allow-licenses` plus the named single-package exceptions in
  `allow-dependencies-licenses`; an exception is added only by a standards PR with the reason
  recorded next to it.
- Dependabot waits 7 days after a release before proposing it (`cooldown` in `.github/dependabot.yml`).
  Security updates skip the wait.
