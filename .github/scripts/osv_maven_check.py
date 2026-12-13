"""Check the control plane's resolved Maven dependencies against OSV.

GitHub's dependency graph does not read Gradle builds, so Dependency Review never sees a Java
package. This script fills that gap: it resolves every Gradle configuration (and the build's own
plugins), asks OSV about each exact version, and fails when a package that this change adds or
moves to a new version has any advisory. Advisories on packages the change leaves alone are
reported as warnings, so a new advisory on an old dependency surfaces without blocking unrelated
work; the coordinator turns each warning into a fix issue.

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
# "--- group:artifact[:version][ -> resolved][ (*|c|n)]" in Gradle's dependency tree.
DEPENDENCY_LINE = re.compile(
    r"--- (?P<coords>\S+)(?: -> (?P<resolved>\S+))?(?: \((?P<marker>[*cn])\))?$"
)
# Constraints (c) and unresolved declarations (n) are not packages on the classpath.
SKIPPED_MARKERS = ("c", "n")

Package = tuple[str, str]


def parse_dependency_tree(output: str) -> set[Package]:
    packages: set[Package] = set()
    for line in output.splitlines():
        match = DEPENDENCY_LINE.search(line.rstrip())
        if match is None or match["marker"] in SKIPPED_MARKERS:
            continue
        parts = match["coords"].split(":")
        if len(parts) < 2 or parts[0] == "project":
            continue
        version = match["resolved"] or (parts[2] if len(parts) > 2 else "")
        if version and "{" not in version:
            packages.add((f"{parts[0]}:{parts[1]}", version))
    return packages


def resolve_packages(project_dir: Path) -> set[Package]:
    gradlew = project_dir.resolve() / ("gradlew.bat" if os.name == "nt" else "gradlew")
    result = subprocess.run(
        [str(gradlew), "-q", "--no-daemon", *GRADLE_TASKS],
        cwd=project_dir,
        capture_output=True,
        text=True,
        check=True,
    )
    return parse_dependency_tree(result.stdout)


def resolve_packages_at(commit: str, project: str) -> set[Package]:
    with tempfile.TemporaryDirectory() as scratch:
        tree = Path(scratch) / "base"
        subprocess.run(["git", "worktree", "add", "--detach", str(tree), commit], check=True)
        try:
            return resolve_packages(tree / project)
        finally:
            subprocess.run(["git", "worktree", "remove", "--force", str(tree)], check=True)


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
    head = resolve_packages(Path(project))
    base = resolve_packages_at(base_commit, project) if base_commit else set()
    changed = head - base
    print(f"{len(head)} resolved Maven packages, {len(changed)} new or changed in this change.")
    failed = False
    for (name, version), ids in sorted(advisories(sorted(head)).items()):
        message = f"{name}@{version} has advisories: {', '.join(ids)}"
        if (name, version) in changed:
            print(f"::error::{message}")
            failed = True
        else:
            print(f"::warning::{message} (already on the base branch)")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else None))
