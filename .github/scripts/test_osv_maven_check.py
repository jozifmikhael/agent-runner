"""Parser tests on trimmed real `gradlew dependencies buildEnvironment` output.

Run from the repository root: python -m unittest discover -s .github/scripts
"""

import contextlib
import io
import subprocess
import unittest
from collections.abc import Sequence
from unittest import mock

from osv_maven_check import (
    UnreadableTreeError,
    UnresolvedDependencyError,
    main,
    parse_dependency_tree,
    resolve_entries,
)

REAL_TREE = r"""
------------------------------------------------------------
Root project 'control-plane'
------------------------------------------------------------

annotationProcessor - Annotation processors for source set 'main'.
No dependencies

compileClasspath - Compile classpath for source set 'main'.
+--- org.springframework.boot:spring-boot-starter-flyway -> 4.2.0
|    +--- org.springframework.boot:spring-boot-starter:4.2.0
|    |    \--- org.slf4j:slf4j-api:2.0.19 -> 2.0.20
|    \--- ch.qos.logback:logback-classic:{strictly 1.6.6} -> 1.6.6 (c)
+--- org.springframework.boot:spring-boot-starter-jdbc -> 4.2.0
|    \--- org.springframework.boot:spring-boot-starter:4.2.0 (*)
+--- project control-plane (n)
+--- root project 'control-plane' (*)

implementation - Implementation dependencies for the 'main' feature. (n)
\--- org.postgresql:postgresql (n)

------------------------------------------------------------
Root project 'control-plane'
------------------------------------------------------------

classpath
\--- org.apache.commons:commons-lang3:3.16.0
"""


INSIGHT_OUTPUT = (
    "org.junit.jupiter:junit-jupiter:5.12.2 (selected by rule) FAILED\n"
    "   Failures:\n"
    "      - Could not resolve org.junit.jupiter:junit-jupiter:5.12.2.\n"
    "          - No cached version of org.junit.jupiter:junit-jupiter:5.12.2 "
    "available for offline mode.\n"
)

TASKS = ("dependencies", "buildEnvironment")
# Trimmed stderr of job 152284938385, attempt 2 (run 49469174450): Maven Central refused
# the plugin classpath POM while Gradle was configuring the build.
RATE_LIMITED_STDERR = (
    "FAILURE: Build failed with an exception.\n\n"
    "* What went wrong:\n"
    "A problem occurred configuring root project 'control-plane'.\n"
    "> Could not resolve all artifacts for configuration 'classpath'.\n"
    "   > Could not resolve "
    "org.springframework.boot:spring-boot-buildpack-platform:4.2.0.\n"
    "         > Could not get resource 'https://plugins.gradle.org/m2/org/springframework/boot/"
    "spring-boot-buildpack-platform/4.2.0/spring-boot-buildpack-platform-4.2.0.pom'.\n"
    "            > Could not HEAD 'https://repo.maven.apache.org/maven2/org/springframework/boot/"
    "spring-boot-buildpack-platform/4.2.0/spring-boot-buildpack-platform-4.2.0.pom'.\n"
    "               > Received status code 429 from server: Too Many Requests\n"
)
INSIGHT_CALL = (
    "dependencyInsight",
    "--configuration",
    "runtimeClasspath",
    "--dependency",
    "com.example:lib",
)


def tree_with(line: str) -> str:
    return f"runtimeClasspath - Runtime classpath of source set 'main'.\n{line}\n"


class ParseDependencyTreeTest(unittest.TestCase):
    def test_real_tree_yields_each_resolved_entry_with_its_configuration(self) -> None:
        self.assertEqual(
            parse_dependency_tree(REAL_TREE),
            {
                (
                    "compileClasspath",
                    "org.springframework.boot:spring-boot-starter-flyway",
                    "4.2.0",
                ),
                (
                    "compileClasspath",
                    "org.springframework.boot:spring-boot-starter",
                    "4.2.0",
                ),
                ("compileClasspath", "org.slf4j:slf4j-api", "2.0.20"),
                (
                    "compileClasspath",
                    "org.springframework.boot:spring-boot-starter-jdbc",
                    "4.2.0",
                ),
                ("classpath", "org.apache.commons:commons-lang3", "3.16.0"),
            },
        )

    def test_strict_version_takes_the_resolved_version(self) -> None:
        self.assertEqual(
            parse_dependency_tree(
                tree_with("+--- com.example:lib:{strictly 1.2.3} -> 1.2.3")
            ),
            {("runtimeClasspath", "com.example:lib", "1.2.3")},
        )

    def test_rich_version_takes_the_resolved_version(self) -> None:
        self.assertEqual(
            parse_dependency_tree(
                tree_with("+--- com.example:lib:{require 1.0; reject 1.1} -> 1.0")
            ),
            {("runtimeClasspath", "com.example:lib", "1.0")},
        )

    def test_module_substitution_takes_the_substituted_module(self) -> None:
        self.assertEqual(
            parse_dependency_tree(
                tree_with("+--- com.example:lib:1.0 -> com.other:lib2:2.0")
            ),
            {("runtimeClasspath", "com.other:lib2", "2.0")},
        )

    def test_failed_resolution_raises(self) -> None:
        with self.assertRaisesRegex(UnreadableTreeError, "unresolved dependency"):
            parse_dependency_tree(tree_with("+--- com.example:lib:1.0 FAILED"))

    def test_failed_resolution_names_configuration_and_module(self) -> None:
        with self.assertRaisesRegex(
            UnresolvedDependencyError, "unresolved dependency in runtimeClasspath"
        ) as caught:
            parse_dependency_tree(tree_with("+--- com.example:lib:1.0 FAILED"))
        self.assertEqual(caught.exception.configuration, "runtimeClasspath")
        self.assertEqual(caught.exception.module, "com.example:lib")

    def test_failed_resolution_after_substitution_names_requested_module(self) -> None:
        with self.assertRaises(UnresolvedDependencyError) as caught:
            parse_dependency_tree(
                tree_with("+--- org.junit.jupiter:junit-jupiter:6.1.3 -> 5.12.2 FAILED")
            )
        self.assertEqual(caught.exception.module, "org.junit.jupiter:junit-jupiter")

    def test_failed_line_with_unreadable_module_raises_plain_error(self) -> None:
        with self.assertRaises(UnreadableTreeError) as caught:
            parse_dependency_tree(tree_with("+--- lib FAILED"))
        self.assertNotIsInstance(caught.exception, UnresolvedDependencyError)

    def test_failed_line_before_any_configuration_raises_plain_error(self) -> None:
        with self.assertRaises(UnreadableTreeError) as caught:
            parse_dependency_tree("+--- com.example:lib:1.0 FAILED\n")
        self.assertNotIsInstance(caught.exception, UnresolvedDependencyError)

    def test_unreadable_line_raises(self) -> None:
        with self.assertRaisesRegex(UnreadableTreeError, "com.example:lib:1.0 extra"):
            parse_dependency_tree(tree_with("+--- com.example:lib:1.0 extra"))

    def test_output_with_no_dependencies_raises(self) -> None:
        with self.assertRaisesRegex(UnreadableTreeError, "no resolved dependencies"):
            parse_dependency_tree(
                "compileClasspath - Compile classpath.\nNo dependencies\n"
            )


def done(returncode: int, stdout: str, stderr: str) -> subprocess.CompletedProcess[str]:
    return subprocess.CompletedProcess([], returncode, stdout, stderr)


class ScriptedGradle:
    def __init__(self, responses: list[subprocess.CompletedProcess[str]]) -> None:
        self.responses = list(responses)
        self.calls: list[tuple[str, ...]] = []

    def __call__(self, args: Sequence[str]) -> subprocess.CompletedProcess[str]:
        self.calls.append(tuple(args))
        return self.responses.pop(0)


class ResolveEntriesTest(unittest.TestCase):
    def resolve(
        self, gradle: ScriptedGradle
    ) -> tuple[set[tuple[str, str, str]], list[float], str, str]:
        delays: list[float] = []
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            entries = resolve_entries(gradle, delays.append)
        return entries, delays, out.getvalue(), err.getvalue()

    def fails(
        self, gradle: ScriptedGradle, error: type[Exception]
    ) -> tuple[list[float], str, str]:
        delays: list[float] = []
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            with self.assertRaises(error):
                resolve_entries(gradle, delays.append)
        return delays, out.getvalue(), err.getvalue()

    def test_first_attempt_passes_without_waiting(self) -> None:
        gradle = ScriptedGradle([done(0, REAL_TREE, "")])

        entries, delays, _, _ = self.resolve(gradle)

        self.assertEqual(entries, parse_dependency_tree(REAL_TREE))
        self.assertEqual(gradle.calls, [TASKS])
        self.assertEqual(delays, [])

    def test_failed_entry_prints_cause_and_retries_the_same_tasks(self) -> None:
        failed = tree_with("+--- com.example:lib:1.0 FAILED")
        gradle = ScriptedGradle(
            [done(0, failed, ""), done(0, INSIGHT_OUTPUT, ""), done(0, REAL_TREE, "")]
        )

        entries, delays, out, err = self.resolve(gradle)

        self.assertEqual(entries, parse_dependency_tree(REAL_TREE))
        self.assertEqual(gradle.calls, [TASKS, INSIGHT_CALL, TASKS])
        self.assertEqual(delays, [60])
        self.assertIn("::warning::Gradle resolution attempt 1 of 4 failed", out)
        self.assertIn("retrying in 60s", out)
        self.assertIn("Could not resolve org.junit.jupiter:junit-jupiter:5.12.2", err)

    def test_nonzero_exit_prints_stderr_and_retries(self) -> None:
        gradle = ScriptedGradle(
            [done(1, "", RATE_LIMITED_STDERR), done(0, REAL_TREE, "")]
        )

        entries, delays, _, err = self.resolve(gradle)

        self.assertEqual(entries, parse_dependency_tree(REAL_TREE))
        self.assertEqual(gradle.calls, [TASKS, TASKS])
        self.assertEqual(delays, [60])
        self.assertIn("Received status code 429", err)

    def test_rate_limited_retries_never_refresh_dependencies(self) -> None:
        gradle = ScriptedGradle(
            [done(1, "", RATE_LIMITED_STDERR)] * 3 + [done(0, REAL_TREE, "")]
        )

        entries, delays, out, _ = self.resolve(gradle)

        self.assertEqual(entries, parse_dependency_tree(REAL_TREE))
        self.assertEqual(gradle.calls, [TASKS] * 4)
        self.assertNotIn("--refresh-dependencies", [a for c in gradle.calls for a in c])
        self.assertEqual(delays, [60, 180, 300])
        self.assertNotIn("refresh", out)

    def test_failed_entry_on_every_attempt_fails_the_job(self) -> None:
        failed = tree_with("+--- com.example:lib:1.0 FAILED")
        gradle = ScriptedGradle([done(0, failed, ""), done(0, INSIGHT_OUTPUT, "")] * 4)

        delays, out, _ = self.fails(gradle, UnresolvedDependencyError)

        self.assertEqual(gradle.calls, [TASKS, INSIGHT_CALL] * 4)
        self.assertEqual(delays, [60, 180, 300])
        self.assertIn("::error::Gradle resolution failed after 4 attempts", out)

    def test_nonzero_exit_on_every_attempt_raises_called_process_error(self) -> None:
        gradle = ScriptedGradle([done(1, "", "boom")] * 4)

        delays, _, _ = self.fails(gradle, subprocess.CalledProcessError)

        self.assertEqual(gradle.calls, [TASKS] * 4)
        self.assertEqual(delays, [60, 180, 300])

    def test_unreadable_line_is_not_retried(self) -> None:
        gradle = ScriptedGradle(
            [done(0, tree_with("+--- com.example:lib:1.0 extra"), "")]
        )

        delays, _, _ = self.fails(gradle, UnreadableTreeError)

        self.assertEqual(len(gradle.calls), 1)
        self.assertEqual(delays, [])

    def test_empty_tree_is_not_retried(self) -> None:
        gradle = ScriptedGradle(
            [done(0, "compileClasspath - x\nNo dependencies\n", "")]
        )

        delays, _, _ = self.fails(gradle, UnreadableTreeError)

        self.assertEqual(len(gradle.calls), 1)
        self.assertEqual(delays, [])

    def test_buildscript_failure_skips_insight(self) -> None:
        failed = "classpath\n\\--- org.apache.commons:commons-lang3:3.22.0 FAILED\n"
        gradle = ScriptedGradle([done(0, failed, ""), done(0, REAL_TREE, "")])

        _, _, _, err = self.resolve(gradle)

        self.assertEqual(gradle.calls, [TASKS, TASKS])
        self.assertIn("cannot read the buildscript classpath", err)


class MainTest(unittest.TestCase):
    def test_base_branch_advisory_warns_with_configurations(self) -> None:
        entries = {
            ("classpath", "org.example:lib", "1.0.0"),
            ("runtimeClasspath", "org.example:lib", "1.0.0"),
        }
        out = io.StringIO()
        with (
            mock.patch("osv_maven_check.resolve_entries", return_value=entries),
            mock.patch("osv_maven_check.resolve_entries_at", return_value=entries),
            mock.patch(
                "osv_maven_check.advisories",
                return_value={("org.example:lib", "1.0.0"): ["GHSA-test-0000"]},
            ),
            contextlib.redirect_stdout(out),
        ):
            status = main(".", "base-commit")

        self.assertEqual(status, 0)
        self.assertIn(
            "::warning::org.example:lib@1.0.0 has advisories: GHSA-test-0000 "
            "(already on the base branch, in classpath, runtimeClasspath)",
            out.getvalue().splitlines(),
        )


if __name__ == "__main__":
    unittest.main()
