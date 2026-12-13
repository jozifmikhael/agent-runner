"""Parser tests on trimmed real `gradlew dependencies buildEnvironment` output.

Run from the repository root: python -m unittest discover -s .github/scripts
"""

import unittest

from osv_maven_check import UnreadableTreeError, parse_dependency_tree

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

    def test_unreadable_line_raises(self) -> None:
        with self.assertRaisesRegex(UnreadableTreeError, "com.example:lib:1.0 extra"):
            parse_dependency_tree(tree_with("+--- com.example:lib:1.0 extra"))

    def test_output_with_no_dependencies_raises(self) -> None:
        with self.assertRaisesRegex(UnreadableTreeError, "no resolved dependencies"):
            parse_dependency_tree(
                "compileClasspath - Compile classpath.\nNo dependencies\n"
            )


if __name__ == "__main__":
    unittest.main()
