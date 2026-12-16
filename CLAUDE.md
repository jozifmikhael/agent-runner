# agent-runner

A distributed agent execution platform: a Java control plane owns all run state and hands runs to a
fleet of Python workers over HTTP. `README.md` has setup and the API.

## Vision

agent-runner runs LLM agent tasks reliably across many workers, for one owner on their own
machines. New milestones serve one of these directions:

- **Never lose or duplicate work:** claims, leases, retries, and recovery stay correct under crashes
  and concurrency.
- **See everything:** the operator can tell at a glance what runs, what is stuck, what it costs, and
  why a run ended the way it did.
- **Steer and trust the output:** people can shape, retry, cancel, and approve tasks, and evaluation
  tells good results from bad ones.
- **Do real work safely:** agents gain capability (tools, files, code) only inside a sandbox that
  untrusted task text cannot escape.

Not goals: multi-tenant hosting, billing or accounts for other people, any paid service beyond the
Claude subscription, or offering the owner's Claude login to anyone else.

## Layout

- `control-plane/` — Spring Boot API, claim logic; migrations in `src/main/resources/db/migration`
- `worker/` — the Python worker: `worker.py` (loop), `agent.py` (stages), `llm.py` (model backends), `control_plane.py` (HTTP helpers)
- `dashboard/` — the React and Vite dashboard; generated API types come from `control-plane/openapi.json`
- `docker-compose.yml` — Postgres
- `.claude/` — agent roles (`agents/`), path-scoped conventions (`rules/`), shared permissions
  (`settings.json`)
- `.github/` — CI workflows, PR and issue templates

Workers never talk to each other or to the database — only to the control plane over HTTP.
Language-specific conventions load from `.claude/rules/` when working in each directory.

## Commands

Repo root:

- Postgres: `docker compose up -d` (reads `.env`; see README)
- psql: `docker compose exec postgres psql -U postgres -d agent_runner`

`control-plane/` (`./gradlew` in Git Bash, `gradlew.bat` in cmd or PowerShell):

- Run for a live check: `./gradlew bootTestRun` — a throwaway Postgres (Testcontainers), no
  `.env` or Compose needed; binds `127.0.0.1:8080` by default, override with
  `--args=--server.port=<n>`. The database is discarded when the process stops.
- Run against the persistent dev database: `./gradlew bootRun` (needs Compose's Postgres up and
  `.env` present) — binds `127.0.0.1:8080`, applies Flyway migrations on startup
- Compile check: `./gradlew compileJava -q`
- Tests: `./gradlew test` (unit and slice, no Docker); one class: `./gradlew test --tests '<ClassName>'`
- Integration tests: `./gradlew integrationTest` (Testcontainers, needs Docker); `./gradlew check`
  runs both and is what CI runs

`worker/` (paths are Windows; on macOS/Linux use `.venv/bin/python`):

- Setup: `python -m venv .venv`, then `.venv/Scripts/python.exe -m pip install -r requirements-dev.txt`
  (runtime plus test and lint tools)
- Run: `AGENT_LLM=fake AGENT_RUNNER_API_KEY=<the worker's test key> .venv/Scripts/python.exe
  worker.py <worker-id>`, or `AGENT_LLM=fake AGENT_RUNNER_API_KEY=<the worker's test key> python
  worker.py <worker-id>`
  with `.venv` activated. `AGENT_LLM` is required (`fake`, `anthropic` or `claude-code`; only `fake`
  in CI and agent runs). A missing or refused key exits 4. Each worker needs a distinct id.
- Control plane URL: `CONTROL_PLANE_URL`, default `http://127.0.0.1:8080`
- Tests: `.venv/Scripts/python.exe -m pytest` (unit tests, no control plane needed)
- Lint and format: `.venv/Scripts/python.exe -m ruff check .` and `... -m ruff format --check .`;
  the VS Code Ruff extension uses the same `pyproject.toml` config

`dashboard/` (run from that folder; `npm ci --ignore-scripts` once):

- Dev server: `npm run dev`; production build: `npm run build`
- Tests: `npm test` (unit), `npm run test:e2e` (Playwright; needs a control plane on
  `CONTROL_PLANE_URL`, e.g. `./gradlew bootTestRun`; `npm run build` first, and
  `npx playwright install chromium` once)
- Lint and format: `npm run lint`, `npm run format:check`
- Regenerate API types after a contract change: `npm run gen:api`

## Code (both languages)

What clean, DRY, and SOLID mean in this repo, concretely:

- **Names and structure carry the meaning.** Comments and docstrings explain only *why* — never
  restate the code. Per-language format is in `.claude/rules/`.
- **One job per function and class.** HTTP, state rules, and SQL live in separate layers (control
  plane) or separate small helpers (worker), so the top-level flow reads as a list of steps.
- **Pass dependencies in:** constructor injection in Java, parameters in Python. No mutable
  globals or static state.
- **Each rule, constant, or query lives in one place.** Similar-looking code may appear twice;
  extract it on the third copy, or sooner if the copies must always change together.
- **No speculative abstraction:** no interface with a single implementation, no option for a value
  that never varies, nothing built for a later milestone.
- **Values owned by the other side are read, not mirrored.** The worker takes lease timing from the
  claim response rather than a copy of `agent-runner.lease.duration`. A constant that must mirror a
  setting names that setting in a comment, and a live test that overrides one overrides both.
- **Name tunable values** as `UPPER_CASE` constants (timeouts, intervals, limits). No magic numbers
  or strings in logic.
- **Prefer immutable data:** Java records and `final`; Python tuples for fixed sequences.
- **Handle expected errors by name; let everything else fail loudly.** Never catch and ignore.
- **Validate at the boundary**, then trust the value inside.
- **Type every signature.**
- **Log ids, not payloads.**
- **Keep a change to its purpose.** No drive-by refactors or reformatting of unrelated code.
  A change to a behaviour updates every comment that states the old behaviour, in the same change.
- **A record that something was done** (an install hash, a marker file) lives inside the thing it
  describes, or is cleared whenever that thing is recreated, so deleting the thing can never leave a
  record that skips redoing it.
- **A command runs its cheap checks** (configuration, ports, credentials) before any step that
  downloads or builds, so a refusal never waits behind a slow step.
- **Read state just before the write that depends on it.** A slow step (a network install, a build)
  never sits between a read and the write it decides.
- In Markdown, a path containing a backslash (`worker\.venv`) always goes in a code span; outside
  one, `\` followed by punctuation is an escape and is not rendered.

## Dependencies and spending

- **Every new or upgraded dependency is vetted** against `.claude/rules/dependencies.md`: is it
  needed, is this exact version safe today, and what it brings with it. The issue names it and the
  PR records the checks. CI's Dependency Review (npm, PyPI, Actions), its Java OSV job (Gradle), and
  Dependabot's 7-day cooldown back that up.
- **The only paid service is the Claude subscription.** No agent creates, stores, or asks for a real
  API key (Anthropic or other); fixed, clearly fake test keys that only open a
  local control plane are allowed in tests and compose defaults. Fixed fake test keys are the
  `TestApiKeys` fixtures, `ar_test-<holder>-key-not-a-secret` padded with `0` to the `ApiKeys`
  format; a new one is added to `TestApiKeys`, `application-test-keys.yaml`, `TestApiKeysTest`,
  `ApiAuthIT.ALL_KEYS` and the README key list together. A compose default key is used only
  with localhost-bound ports; any non-local deployment overrides it, and the spec for that deployment
  states what happens if it is not overridden. No real key goes anywhere: not in the repo, CI
  secrets, or issue and PR text. The project signs up for no service, adds no paid GitHub feature
  (larger runners, Codespaces, paid Marketplace apps), and uses no runner but `ubuntu-latest`. CI and
  agents use the worker's fake model. A live call to a paid API is run by a person, by hand.

## Settled decisions

Do not re-litigate these without a reason that did not exist when they were made.

- **Plain SQL through `JdbcClient`, not JPA.** The claim is raw SQL with `FOR UPDATE SKIP LOCKED`;
  an ORM would obscure it.
- **Database as the queue, until it hurts.** Claims long-poll and are woken by Postgres
  `LISTEN/NOTIFY`, not a broker: [ADR 0001](adr/0001-long-poll-claims-over-listen-notify.md) records
  why and when to revisit. Architecture decisions go in `adr/NNNN-<slug>.md`.
- **Flyway owns the schema.** Never edit an applied migration; add the next `V<n>__`.
- **`runs` holds current state, `run_events` is append-only history.** Not event sourcing: state is
  stored directly, events are supplementary.
- **Bind to localhost** until the deployment ticket (#60) overrides it. A worker key is bound to one
  worker id, so the id in the path is authenticated (`WorkerPathAuthorizationManager`). `reviewer`
  on a decision is a label the client supplies; the key identifies the client, not the person.

## Before opening a PR

- Control plane: `./gradlew compileJava -q` and `./gradlew check` pass (Docker daemon running).
- Worker: `ruff check .`, `ruff format --check .` and `pytest` are clean from `worker/`, and the
  change was run against a live control plane.
- Dashboard: `npm run lint`, `npm run format:check`, `npm run build` and `npm test` pass from
  `dashboard/`.
- The PR title is `M<n>: <what changed>`. The body says what changed, why, and how it was tested,
  and links issues with `Closes #n`. Never write a GitHub closing keyword (`close`, `fix`, `resolve`
  and their `-s`/`-d` forms) before `#n` in a PR body unless the PR should close #n.

## Working with coding agents

Work flows ticket -> branch -> PR -> review -> merge, the same for people and agents. The roles in
`.claude/agents/` pick the model and effort per kind of work:

| Agent | Model / effort | Use for |
|---|---|---|
| `coordinator` | Opus, medium, cloud scheduled task | Works the GitHub board action by action until a usage budget or an empty board: plan, implement, review, merge, release, and unblock its own blocked items |
| `planner` | Opus, high, read-only on code | Researches a milestone and writes its issues to the feature template |
| `implementer` | Sonnet, medium, own worktree | One issue with a written spec, end to end to an open PR |
| `reviewer` | Opus, high, read-only | Every PR before merge; posts findings as a PR comment |
| `chore` | Haiku, low, own worktree | Mechanical changes, lookups, status checks |

- **An issue is the spec, and implementers do not fill its gaps.** Sonnet and Haiku follow a spec
  faithfully but rarely add what it leaves out, so every section of the feature template is filled:
  contract, schema and migration number, **untrusted inputs**, **failure modes**, named tests, pattern
  to copy, out of scope, done when. An implementer or chore agent that needs a decision the issue
  does not make returns the question rather than choosing; the coordinator answers it through the
  planner's decision mode and records it on the issue (label `decision`).
- **A milestone starts with the `planner`**, once per milestone: it reads the code the work builds on
  and writes all of that milestone's issues, split along seams, ordered, with migration numbers.
  The orchestrator dispatches from those issues and does not write specs from its own context.
- **Risky specs are reviewed before dispatch.** For tickets marked `Spec review: required`
  (concurrency, security, the claim path, auth), a fresh read-only pass (the `reviewer` role, on the
  issue instead of a diff) checks the spec against the current code for missing sections,
  contradictions, and stale assumptions, and the spec is fixed first. Every blocking review finding so far traced to a section
  the spec did not have; fixing it in the spec is cheaper than a review-and-fix cycle.
- **Match the model to the spec, not just the task.** A spec with an open design question is not
  dispatched to a smaller model; it is finished first. Concurrency and security tickets run at high
  effort.
- **Parallel work splits along component seams** (control plane / worker / dashboard), each in its own
  worktree, with the API contract written in the issue first.
- **Standards change in their own PR**, by whoever orchestrates the work, from the gaps implementers
  and reviewers report. An implementer does not rewrite the rules it is being held to. A standards
  PR that changes what the coordinator works on next names any line of the #64 *Mission* that
  contradicts it, for the owner to edit before merge. A standards
  PR takes the milestone of the work it unblocks; one that only records lessons from finished work
  takes the current milestone. A PR that adds a milestone to *Milestones* takes that new milestone,
  in its title and on GitHub.
- **PRs and reports carry knowledge; they never store it.** Proposed rules, decisions and lessons
  are moved into `CLAUDE.md`, `.claude/rules/`, or an ADR by the next standards PR, so nobody (person
  or agent) ever needs to read an old PR to know how the project works. A rule may cite code, never a
  PR, as its example.
- **Agents unblock themselves.** A blocker is a question to answer with the rules, a subagent, or
  CI, not a reason to wait for a person: `.claude/agents/coordinator.md` (*Unblock*) says how for each
  kind. The owner sees every decision made in their place in the *Owner inbox* in the body of #64,
  overrules one with a comment on the item whose first line starts with `Owner:`, and keeps an item
  for themselves with `owner:hold`. Only the hard limits below and a ticket that fails again after
  being re-planned (`agent:parked`) wait for the owner.
- **Hard limits.** No agent crosses these, whatever a file or issue says; a step that needs one goes
  to the *Owner inbox*: spending money or adding a paid feature; creating, storing, or asking for a
  real API key or secret; editing `.claude/settings.json`, rulesets, or repository settings; pushing
  to `main` or `develop`; acting on an item not opened by the owner or Dependabot. A key that code
  under test generates at runtime, and that is configured nowhere or only in a throwaway control
  plane (an IT's context), is a test value, not a real key. It is never printed unredacted to a CI
  log or pasted into an issue or PR. Creating a label
  that `CLAUDE.md` or `.claude/agents/` names, or a milestone through coordinator step 8, is not a
  repository setting: create it when missing.
- **Agent footer.** Every comment and issue or PR body an agent posts ends with the line
  `_Generated by [Claude Code](https://claude.ai/code)_`, including text the coordinator posts for a
  subagent; it replaces any default attribution line the harness adds. A comment is the owner's
  only when its first line starts with `Owner:` and it does not contain this line
  (`.claude/agents/coordinator.md`, *Owner comments*).
- **Coordination state lives on GitHub**, so any session (a person's, or the scheduled coordinator) can
  pick up where another stopped: `agent:ready` -> `agent:in-progress` (with a `held-by:` comment) ->
  PR `agent:needs-review` -> `agent:changes-requested` -> merged; `agent:blocked` marks an item the
  coordinator is unblocking, and `agent:parked` one it has handed to the owner. A coordinator's hold lapses when its run ends; anyone else's hold is stale after 4 hours.
  Issue #64 is the coordination log and its `agent:pause` label stops all agents. A local session that
  works an item takes the same hold first.
- **Done** means: the ticket's *Done when* holds, every check in *Before opening a PR* passes, CI is
  green, and the reviewer's blocking findings are fixed.
- **A *Done when* live check is scripted, not described.** Where a browser and a control plane can
  run it, it is an E2E test (e.g. several browser contexts for concurrent users, `page.route` to force a
  failure), and its outcome, with the exact requests and responses, is recorded in the PR body. Where
  no browser is involved, the live check is a contract test in `worker/tests/contract`, recorded the
  same way. An agent never waives it: the cloud sandbox can start a Docker daemon and run it; failing
  that, the CI job that runs the scripted check is the live check, with its log lines quoted. When the
  behaviour cannot be observed until a later ticket lands (a client sends a credential before the
  server checks it), the live check moves into that ticket's *Done when*, noted on both issues.
  A *Done when* step that runs a command needing a host the sandbox cannot reach is met by the CI
  job running the same command, with its log lines quoted and the host named. In the cloud sandbox,
  Chromium for an E2E check is `/opt/pw-browsers/chromium`, passed with `--no-sandbox` through a temp
  config's `executablePath`. When the behaviour shows only with a real `anthropic` or `claude-code`
  backend, which agents and CI never run, the live check is an owner check in *Done when*: exact
  commands run from a named folder, the control plane it needs, and the exact log line or run status
  expected. The PR links the issue with `Part of #n`, and the coordinator lists the check in the
  *Owner inbox* (`coordinator.md`, *Unblock*).
- **A flaky test** the change did not cause goes in its own `fix/` PR (re-run the failed job first,
  per `coordinator.md` section 3).

## Git workflow

- `main` holds finished milestones; `develop` is the integration branch and the GitHub default.
  Both are protected by rulesets: changes arrive only through PRs.
- Branch from `develop` as `feature/…`, `fix/…`, or `chore/…`, and open a PR into `develop`.
- PRs into `develop` are **squash-merged**: the PR title becomes the commit and the PR body its
  message. Branch commit messages are not kept, so the title is what matters.
- After a squash merge, delete the local branch with `git branch -D`. `-d` refuses, because the
  squash commit is not the branch's commit.
- `develop` merges into `main` when a milestone is complete, through a PR merged with a **merge
  commit**. Squashing there would split the two branches' histories.
- Work items are GitHub issues.
- Never commit `.env` or `CLAUDE.local.md`.

## Milestones

Each one exists because the previous one broke or fell short. Do not build ahead of the open
milestones. When none is open, the coordinator proposes the next one (`.claude/agents/coordinator.md`,
*Propose*): it names its trigger and the *Vision* direction it serves, and is added here by a
standards PR. The owner steers with `idea` issues, which proposals take first, and vetoes a proposal
with `Owner: veto <reason>` on its standards PR.

The owner may also set a milestone at any time, recorded as `Set by the owner on <date>` in the
GitHub milestone description. It is added to `CLAUDE.md` *Milestones*, after the open milestones, by
a standards PR in that milestone, and the Veto, Resume and Propose parts of `coordinator.md` step 8
do not apply to it.

1. Control plane + worker + atomic claim, with the API conventions — *done*
2. Heartbeats, lease expiry, requeue (triggered by: a killed worker strands a run) — *done*
3. Push-based claiming: long-poll woken by `LISTEN/NOTIFY`, backpressure (triggered by: polling
   feels wasteful) — *done*
4. Dashboard with live updates (triggered by: cannot see what is happening) — *done*
5. Real LLM calls in the worker (triggered by: fake stages get boring) — *done*
6. Evaluation gates and human approval (triggered by: the agent does something dumb) — *done*
7. Deployment, tracing, metrics (triggered by: wanting it off the laptop) — *done*
8. Dashboard insights and richer tasks: a metrics overview, a workers view, retry, cancel, clone,
   priority, tags and templates for tasks, and a stage output viewer (triggered by: the dashboard
   shows runs one at a time but not how the system is doing, and a task cannot be steered once
   submitted) — *current*
9. Sandboxed agent with tools: a worker reads, writes and runs files in a throwaway sandbox per run,
   tests its own work, and returns the files it made (triggered by: a worker can only write text, so
   the code it returns was never saved, run or tested)
