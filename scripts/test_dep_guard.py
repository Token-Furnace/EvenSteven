"""Tests for check_dep_guard.py (#12 cellular-base dependency guard).

Hermetic: synthetic trees are tempfile copies of only the Gradle files the
checker needs (settings.gradle.kts, gradle/libs.versions.toml and every
module build.gradle.kts), mutated only inside the temp tree. The current
repo tree is also run read-only as the passing tree.

Designation under test (see check_dep_guard.py docstring): the cellular
base app module is :shell (shell/build.gradle.kts, applicationId
org.evensteven.phone, always included), not the full engine app :app,
which legitimately declares libs.linphone.sdk today (app/build.gradle.kts:
178). ":app" in the issue text is therefore read as "the base app module".
"""

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
CHK = HERE / "check_dep_guard.py"


def copy_gradle_tree(dest):
    """Copy settings + version catalog + every build.gradle.kts to dest."""
    dest = Path(dest)
    for rel in ("settings.gradle.kts", "gradle/libs.versions.toml"):
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text((ROOT / rel).read_text())
    for src in sorted(ROOT.rglob("build.gradle.kts")):
        rel = src.relative_to(ROOT)
        if "build" in rel.parts or ".git" in rel.parts:
            continue
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(src.read_text())
    return dest


def append_dependency(tree, rel, declaration):
    p = Path(tree) / rel
    p.write_text(p.read_text()
                 + f"\ndependencies {{\n    {declaration}\n}}\n")


class DepGuardTests(unittest.TestCase):
    def run_guard(self, tree, *extra):
        return subprocess.run(
            [sys.executable, str(CHK), str(tree), *extra],
            capture_output=True, text=True, timeout=30)

    def make_tree(self, mutate=None):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        tree = copy_gradle_tree(tmp.name)
        if mutate:
            mutate(tree)
        return tree

    def assert_pass(self, result):
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("dep-guard: PASS", result.stdout)

    def assert_fail(self, result, *needles):
        out = result.stdout + result.stderr
        self.assertEqual(result.returncode, 1, out)
        self.assertIn("VIOLATION", out)
        self.assertIn("dep-guard: FAIL", out)
        for needle in needles:
            self.assertIn(needle, out)

    # -- passing trees -----------------------------------------------------

    def test_current_repo_passes(self):
        self.assert_pass(self.run_guard(ROOT))

    def test_copied_current_tree_passes(self):
        self.assert_pass(self.run_guard(self.make_tree()))

    def test_full_app_engine_dep_is_informational_note(self):
        # :app's legitimate Linphone dep is reported, not hidden, and does
        # not fail the :shell base guard (see module docstring).
        out = self.run_guard(ROOT).stdout
        self.assertIn("app/build.gradle.kts:178", out)
        self.assertIn(":app (outside base closure)", out)

    def test_engine_in_test_configuration_only_passes_with_note(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            "testImplementation(libs.linphone.sdk)"))
        result = self.run_guard(tree)
        self.assert_pass(result)
        self.assertIn("non-shipping(test)", result.stdout)

    # -- failing trees: direct engine deps in the base app module ----------

    def test_direct_engine_catalog_dep_in_base_app_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            "implementation(libs.linphone.sdk)"))
        self.assert_fail(self.run_guard(tree),
                         "shell/build.gradle.kts", "linphone")

    def test_direct_engine_string_coordinate_in_base_app_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation("com.example.linphone:linphone-sdk:1.0")'))
        self.assert_fail(self.run_guard(tree),
                         "shell/build.gradle.kts", "com.example.linphone")

    def test_baresip_artifact_in_base_library_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell-ui/build.gradle.kts",
            'implementation("org.baresip:baresip-android:1.0")'))
        self.assert_fail(self.run_guard(tree),
                         "shell-ui/build.gradle.kts", "baresip")

    def test_engine_hidden_behind_innocent_alias_fails(self):
        def mutate(t):
            catalog = Path(t) / "gradle/libs.versions.toml"
            catalog.write_text(catalog.read_text().replace(
                "[plugins]",
                'hidden-engine = { group = "org.linphone", '
                'name = "linphone-sdk-android", version = "1" }\n\n'
                "[plugins]"))
            append_dependency(t, "shell/build.gradle.kts",
                              "implementation(libs.hidden.engine)")
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "shell/build.gradle.kts", "org.linphone")

    def test_local_aar_in_base_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation(files("libs/tailscale-bridge.aar"))'))
        self.assert_fail(self.run_guard(tree),
                         "shell/build.gradle.kts", ".aar")

    # -- failing trees: project() graph ------------------------------------

    def test_engine_project_module_in_base_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell-ui/build.gradle.kts",
            'implementation(project(":engine-linphone"))'))
        self.assert_fail(self.run_guard(tree),
                         "shell-ui/build.gradle.kts", ":engine-linphone")

    def test_transitive_engine_in_base_library_fails(self):
        # :shell -> :shell-ui -> :shell-settings (two project hops), the
        # engine artifact is declared in the deepest base library.
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell-settings/build.gradle.kts",
            "implementation(libs.linphone.sdk)"))
        self.assert_fail(self.run_guard(tree),
                         "shell-settings/build.gradle.kts",
                         ":shell -> :shell-ui -> :shell-settings")

    def test_engine_in_project_pulled_into_base_fails(self):
        def mutate(t):
            append_dependency(t, "shell/build.gradle.kts",
                              'implementation(project(":feature-api"))')
            append_dependency(t, "feature-api/build.gradle.kts",
                              "implementation(libs.linphone.sdk)")
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "feature-api/build.gradle.kts",
                         ":shell -> :feature-api")

    def test_unknown_project_in_base_fails_closed(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation(project(":mystery"))'))
        self.assert_fail(self.run_guard(tree), ":mystery")

    def test_designating_full_app_as_base_flags_it(self):
        # --base is the escape hatch for the day :app becomes the base:
        # today it must (correctly) flag :app's current Linphone dep.
        self.assert_fail(self.run_guard(ROOT, "--base", ":app"),
                         "app/build.gradle.kts:178")

    # -- input errors: exit 2, never a fake pass ---------------------------

    def test_missing_settings_exit2(self):
        with tempfile.TemporaryDirectory() as d:
            result = self.run_guard(d)
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)

    def test_missing_base_build_file_exit2(self):
        tree = self.make_tree(lambda t: (Path(t) / "shell"
                                         / "build.gradle.kts").unlink())
        result = self.run_guard(tree)
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
