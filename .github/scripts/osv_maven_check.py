"""Check the control plane's resolved Maven dependencies against OSV.

GitHub's dependency graph does not read Gradle builds, so Dependency Review never sees a
Java package. This script fills that gap: it resolves every Gradle configuration (and
the build's own plugins), asks OSV about each exact version, and fails when a package
that this change adds to a configuration, or moves to a new version, has any advisory.
Advisories on entries the change leaves alone are reported as warnings, so a new
advisory on an old dependency surfaces without blocking unrelated work; the coordinator
turns each warning into a fix issue.

The parser fails closed: a dependency line it cannot read, a FAILED resolution, or an
empty result stops the job, because a required check must not pass by skipping
(.claude/rules/ci.md).

Usage: osv_maven_check.py <gradle project dir> [<base commit>]
"""

import json
import os
import re
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path

OSV_BATCH_URL = "https://api.osv.dev/v1/querybatch"
OSV_TIMEOUT_SECONDS = 60
GRADLE_TASKS = ("dependencies", "buildEnvironment")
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


class UnreadableTreeError(Exception):
    """Gradle printed a dependency line this script cannot read as a package."""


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
            raise UnreadableTreeError(f"unresolved dependency: {line}")
        text = text.removesuffix(REPEAT_MARKER)
        name, version = parse_dependency(text, line)
        entries.add((configuration, name, version))
    if not entries:
        raise UnreadableTreeError("no resolved dependencies in Gradle's output")
    return entries


def resolve_entries(project_dir: Path) -> set[Entry]:
    gradlew = project_dir.resolve() / ("gradlew.bat" if os.name == "nt" else "gradlew")
    result = subprocess.run(
        [str(gradlew), "-q", "--no-daemon", *GRADLE_TASKS],
        cwd=project_dir,
        capture_output=True,
        text=True,
    )
    if result.returncode != 0:
        print(result.stderr, file=sys.stderr)
        result.check_returncode()
    return parse_dependency_tree(result.stdout)


def resolve_entries_at(commit: str, project: str) -> set[Entry]:
    with tempfile.TemporaryDirectory() as scratch:
        tree = Path(scratch) / "base"
        subprocess.run(
            ["git", "worktree", "add", "--detach", str(tree), commit], check=True
        )
        try:
            return resolve_entries(tree / project)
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
    head = resolve_entries(Path(project))
    base = resolve_entries_at(base_commit, project) if base_commit else set()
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
            print(f"::warning::{message} (already on the base branch)")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else None))
