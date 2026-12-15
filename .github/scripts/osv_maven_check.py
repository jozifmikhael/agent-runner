"""Check the control plane's resolved Maven dependencies against OSV.

GitHub's dependency graph does not read Gradle builds, so Dependency Review never sees a
Java package. This script fills that gap: it resolves every Gradle configuration (and
the build's own plugins), asks OSV about each exact version, and fails when a package
that this change adds to a configuration, or moves to a new version, has any advisory.
Advisories on entries the change leaves alone are reported as warnings, so a new
advisory on an old dependency surfaces without blocking unrelated work; the coordinator
turns each warning into a fix issue.

The parser fails closed, because a required check must not pass by skipping
(.claude/rules/ci.md). A FAILED resolution or a Gradle error has its cause printed and
is retried in a new Gradle process after a wait, and it stops the job after the last
attempt. Retries never pass --refresh-dependencies: Gradle keeps what earlier attempts
downloaded, so a retry asks the registry only for what is still missing, while a
refresh would re-request every artifact from a registry that is already refusing
requests. A dependency line it cannot read, or an empty result, stops the job
at once.

Usage: osv_maven_check.py <gradle project dir> [<base commit>]
"""

import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.request
from collections.abc import Callable, Sequence
from pathlib import Path

OSV_BATCH_URL = "https://api.osv.dev/v1/querybatch"
OSV_TIMEOUT_SECONDS = 60
GRADLE_TASKS = ("dependencies", "buildEnvironment")
# The wait before each retry; one more attempt than there are delays. Each retry is a
# new Gradle process: it re-enables a repository Gradle disabled after an error, and it
# fetches only what earlier attempts did not cache.
RETRY_DELAYS_SECONDS = (60, 180, 300)
INSIGHT_TASK = "dependencyInsight"
# The configuration `buildEnvironment` prints; dependencyInsight cannot read it.
BUILDSCRIPT_CONFIGURATION = "classpath"
MODULE_NAME = re.compile(r"^[\w.-]+:[\w.-]+$")
# A configuration header: "runtimeClasspath - Runtime classpath of ...", or
# "classpath" alone.
CONFIGURATION_HEADER = re.compile(r"^(?P<name>[A-Za-z][\w.-]*)(?: - .*)?$")
TREE_BRANCH = "--- "
RESOLVES_TO = " -> "
# Constraints (c) and unresolved declarations (n) are not packages on the classpath.
SKIPPED_MARKERS = (" (c)", " (n)")
REPEAT_MARKER = " (*)"
FAILED_MARKER = " FAILED"
# Project dependencies ("project :x", or "root project 'x'" for test fixtures).
PROJECT_PREFIXES = ("project ", "root project ")

Package = tuple[str, str]
Entry = tuple[str, str, str]
GradleRun = Callable[[Sequence[str]], subprocess.CompletedProcess[str]]
Sleep = Callable[[float], None]


class UnreadableTreeError(Exception):
    """Gradle printed a dependency line this script cannot read as a package."""


class UnresolvedDependencyError(UnreadableTreeError):
    """Gradle printed FAILED for a dependency in a configuration."""

    def __init__(self, configuration: str, module: str, line: str) -> None:
        super().__init__(f"unresolved dependency in {configuration}: {line}")
        self.configuration = configuration
        self.module = module


def parse_coordinates(text: str, line: str) -> Package:
    parts = text.split(":")
    if len(parts) != 3 or not all(parts) or "{" in parts[2] or " " in parts[2]:
        raise UnreadableTreeError(line)
    return f"{parts[0]}:{parts[1]}", parts[2]


def parse_dependency(text: str, line: str) -> Package:
    if RESOLVES_TO not in text:
        return parse_coordinates(text, line)
    requested, resolved = text.rsplit(RESOLVES_TO, 1)
    if ":" in resolved:
        return parse_coordinates(resolved, line)
    name_parts = requested.split(":")
    if len(name_parts) < 2 or not resolved or " " in resolved:
        raise UnreadableTreeError(line)
    return f"{name_parts[0]}:{name_parts[1]}", resolved


def failed_line_error(configuration: str, text: str, line: str) -> UnreadableTreeError:
    requested = text.removesuffix(FAILED_MARKER).split(RESOLVES_TO, 1)[0]
    module = ":".join(requested.split(":")[:2])
    if not configuration or not MODULE_NAME.match(module):
        return UnreadableTreeError(line)
    return UnresolvedDependencyError(configuration, module, line)


def parse_dependency_tree(output: str) -> set[Entry]:
    entries: set[Entry] = set()
    configuration = ""
    for raw_line in output.splitlines():
        line = raw_line.rstrip()
        header = CONFIGURATION_HEADER.match(line)
        if header:
            configuration = header["name"]
            continue
        if TREE_BRANCH not in line:
            continue
        text = line.split(TREE_BRANCH, 1)[1]
        if text.startswith(PROJECT_PREFIXES) or text.endswith(SKIPPED_MARKERS):
            continue
        if text.endswith(FAILED_MARKER):
            raise failed_line_error(configuration, text, line)
        text = text.removesuffix(REPEAT_MARKER)
        name, version = parse_dependency(text, line)
        entries.add((configuration, name, version))
    if not entries:
        raise UnreadableTreeError("no resolved dependencies in Gradle's output")
    return entries


def gradle_runner(project_dir: Path) -> GradleRun:
    gradlew = project_dir.resolve() / ("gradlew.bat" if os.name == "nt" else "gradlew")

    def run_gradle(args: Sequence[str]) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [str(gradlew), "-q", "--no-daemon", *args],
            cwd=project_dir,
            capture_output=True,
            text=True,
        )

    return run_gradle


def print_resolution_cause(
    run_gradle: GradleRun, error: UnresolvedDependencyError
) -> None:
    if error.configuration == BUILDSCRIPT_CONFIGURATION:
        print(
            "dependencyInsight cannot read the buildscript classpath; "
            "Gradle's stderr above has the cause",
            file=sys.stderr,
        )
        return
    insight = run_gradle(
        (
            INSIGHT_TASK,
            "--configuration",
            error.configuration,
            "--dependency",
            error.module,
        )
    )
    print(
        f"Cause of the unresolved {error.module} in {error.configuration} "
        f"({INSIGHT_TASK}, exit {insight.returncode}):",
        file=sys.stderr,
    )
    print(insight.stdout, file=sys.stderr)
    print(insight.stderr, file=sys.stderr)


def resolve_entries(run_gradle: GradleRun, sleep: Sleep) -> set[Entry]:
    total = 1 + len(RETRY_DELAYS_SECONDS)
    for attempt in range(1, total + 1):
        result = run_gradle(GRADLE_TASKS)
        if result.stderr:
            print(result.stderr, file=sys.stderr)
        failure: UnresolvedDependencyError | None = None
        if result.returncode != 0:
            reason = f"gradle exited {result.returncode}"
        else:
            try:
                return parse_dependency_tree(result.stdout)
            except UnresolvedDependencyError as error:
                failure = error
                reason = str(error)
                print_resolution_cause(run_gradle, error)
        if attempt == total:
            print(f"::error::Gradle resolution failed after {total} attempts: {reason}")
            if failure is not None:
                raise failure
            result.check_returncode()
        delay = RETRY_DELAYS_SECONDS[attempt - 1]
        print(
            f"::warning::Gradle resolution attempt {attempt} of {total} failed: "
            f"{reason}; retrying in {delay}s"
        )
        sleep(delay)
    raise AssertionError("unreachable: the last attempt returns or raises")


def resolve_entries_at(commit: str, project: str, sleep: Sleep) -> set[Entry]:
    with tempfile.TemporaryDirectory() as scratch:
        tree = Path(scratch) / "base"
        subprocess.run(
            ["git", "worktree", "add", "--detach", str(tree), commit], check=True
        )
        try:
            return resolve_entries(gradle_runner(tree / project), sleep)
        finally:
            subprocess.run(
                ["git", "worktree", "remove", "--force", str(tree)], check=True
            )


def advisories(packages: list[Package]) -> dict[Package, list[str]]:
    queries = [
        {"package": {"name": name, "ecosystem": "Maven"}, "version": version}
        for name, version in packages
    ]
    request = urllib.request.Request(
        OSV_BATCH_URL,
        data=json.dumps({"queries": queries}).encode(),
        headers={"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(request, timeout=OSV_TIMEOUT_SECONDS) as response:
        results = json.load(response)["results"]
    return {
        package: [vuln["id"] for vuln in result["vulns"]]
        for package, result in zip(packages, results, strict=True)
        if result.get("vulns")
    }


def main(project: str, base_commit: str | None) -> int:
    head = resolve_entries(gradle_runner(Path(project)), time.sleep)
    base = (
        resolve_entries_at(base_commit, project, time.sleep) if base_commit else set()
    )
    changed = head - base
    packages = sorted({(name, version) for _, name, version in head})
    print(
        f"{len(packages)} resolved Maven packages in {len(head)} configuration "
        f"entries, {len(changed)} entries new or changed in this change."
    )
    failed = False
    for (name, version), ids in sorted(advisories(packages).items()):
        added_to = sorted(c for c, n, v in changed if (n, v) == (name, version))
        message = f"{name}@{version} has advisories: {', '.join(ids)}"
        if added_to:
            print(f"::error::{message} (added to {', '.join(added_to)})")
            failed = True
        else:
            configurations = sorted(c for c, n, v in head if (n, v) == (name, version))
            print(
                f"::warning::{message} (already on the base branch, "
                f"in {', '.join(configurations)})"
            )
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else None))
