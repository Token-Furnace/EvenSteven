"""Tests for check_dep_guard.py (#12 cellular-base dependency guard).

Hermetic: synthetic trees are tempfile copies of only the Gradle files the
checker needs (settings.gradle.kts, gradle/libs.versions.toml and every
module build.gradle.kts), mutated only inside the temp tree. The current
repo tree is also run read-only as the passing tree.

Designation under test (see check_dep_guard.py docstring): the cellular
base app module is :shell (shell/build.gradle.kts, applicationId
org.evensteven.phone, always included), not the full engine app :app,
which legitimately declares libs.linphone.sdk today (app/build.gradle.kts:
183). ":app" in the issue text is therefore read as "the base app module".
"""

import re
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
        # :app's legitimate engine deps (:engine-baresip / :engine-linphone)
        # are reported, not hidden, and do not fail the :shell base guard
        # (see module docstring).
        out = self.run_guard(ROOT).stdout
        lines = (ROOT / "app/build.gradle.kts").read_text().splitlines()
        engine_lines = [
            n for n, line in enumerate(lines, 1)
            if 'project(":engine-baresip")' in line
            or 'project(":engine-linphone")' in line
            or "libs.linphone.sdk" in line
        ]
        self.assertEqual(len(engine_lines), 2, engine_lines)
        for line in engine_lines:
            self.assertIn(f"app/build.gradle.kts:{line}", out)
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
        lines = (ROOT / "app/build.gradle.kts").read_text().splitlines()
        engine_line = next(
            n for n, line in enumerate(lines, 1)
            if 'project(":engine-baresip")' in line
        )
        self.assert_fail(self.run_guard(ROOT, "--base", ":app"),
                         f"app/build.gradle.kts:{engine_line}")

    # -- escape hatches (audit #12 G1-G10): each must fail closed ----------

    def test_string_form_catalog_engine_alias_fails(self):
        def mutate(t):
            catalog = Path(t) / "gradle/libs.versions.toml"
            catalog.write_text(catalog.read_text().replace(
                "[plugins]",
                'hiddenstack = "org.linphone:linphone-sdk-android:5.4.129"\n\n'
                "[plugins]"))
            append_dependency(t, "shell/build.gradle.kts",
                              "implementation(libs.hiddenstack)")
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "shell/build.gradle.kts", "org.linphone")

    def test_string_form_catalog_benign_coordinate_passes(self):
        def mutate(t):
            catalog = Path(t) / "gradle/libs.versions.toml"
            catalog.write_text(catalog.read_text().replace(
                "[plugins]",
                'innocentstack = "org.example:innocent-stack:1.0"\n\n'
                "[plugins]"))
            append_dependency(t, "shell/build.gradle.kts",
                              "implementation(libs.innocentstack)")
        self.assert_pass(self.run_guard(self.make_tree(mutate)))

    def test_find_library_existing_engine_alias_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation(libs.findLibrary("linphone-sdk").get())'))
        self.assert_fail(self.run_guard(tree),
                         "shell/build.gradle.kts", "linphone")

    def test_find_library_hidden_engine_alias_fails(self):
        def mutate(t):
            catalog = Path(t) / "gradle/libs.versions.toml"
            catalog.write_text(catalog.read_text().replace(
                "[plugins]",
                'hiddenstack = { group = "org.linphone", '
                'name = "linphone-sdk-android", version = "1" }\n\n'
                "[plugins]"))
            append_dependency(t, "shell/build.gradle.kts",
                              'implementation(libs.findLibrary("hiddenstack").get())')
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "shell/build.gradle.kts", "org.linphone")

    def test_file_tree_aar_in_base_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))'))
        self.assert_fail(self.run_guard(tree),
                         "shell/build.gradle.kts", ".aar")

    def test_file_tree_jar_only_in_base_passes(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar"))))'))
        self.assert_pass(self.run_guard(tree))

    def test_val_project_app_in_base_fails(self):
        def mutate(t):
            p = Path(t) / "shell/build.gradle.kts"
            p.write_text(p.read_text()
                         + '\nval hiddenApp = project(":app")\n'
                         + 'dependencies {\n    implementation(hiddenApp)\n}\n')
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "shell/build.gradle.kts", ":app")

    def test_val_libs_engine_in_base_fails(self):
        def mutate(t):
            p = Path(t) / "shell/build.gradle.kts"
            p.write_text(p.read_text()
                         + '\nval hiddenLib = libs.linphone.sdk\n'
                         + 'dependencies {\n    implementation(hiddenLib)\n}\n')
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "shell/build.gradle.kts", "linphone")

    def test_val_innocent_lib_in_base_passes(self):
        def mutate(t):
            p = Path(t) / "shell/build.gradle.kts"
            p.write_text(p.read_text()
                         + '\nval innocentLib = libs.junit\n'
                         + 'dependencies {\n    implementation(innocentLib)\n}\n')
        self.assert_pass(self.run_guard(self.make_tree(mutate)))

    def test_unresolved_bare_dependency_identifier_exit2(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts", "implementation(hiddenApp)"))
        result = self.run_guard(tree)
        self.assertEqual(result.returncode, 2,
                         result.stdout + result.stderr)
        self.assertIn("unresolved", result.stdout + result.stderr)

    def test_unknown_config_direct_engine_dep_fails(self):
        def mutate(t):
            p = Path(t) / "shell/build.gradle.kts"
            p.write_text(p.read_text()
                         + '\nconfigurations { create("bundled") }\n'
                         + 'dependencies {\n    bundled(libs.linphone.sdk)\n}\n')
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "shell/build.gradle.kts", "linphone")

    def test_unknown_config_direct_innocent_dep_passes(self):
        def mutate(t):
            p = Path(t) / "shell/build.gradle.kts"
            p.write_text(p.read_text()
                         + '\nconfigurations { create("bundled") }\n'
                         + 'dependencies {\n    bundled(libs.junit)\n}\n')
        self.assert_pass(self.run_guard(self.make_tree(mutate)))

    def test_groovy_space_project_dep_fails(self):
        def mutate(t):
            shell = Path(t) / "shell"
            (shell / "build.gradle.kts").unlink()
            (shell / "build.gradle").write_text(
                "dependencies {\n    implementation project(':app')\n}\n")
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "shell/build.gradle", ":app")

    def test_groovy_space_libs_dep_fails(self):
        def mutate(t):
            shell = Path(t) / "shell"
            (shell / "build.gradle.kts").unlink()
            (shell / "build.gradle").write_text(
                "dependencies {\n    implementation libs.linphone.sdk\n}\n")
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "shell/build.gradle", "linphone")

    def test_root_subprojects_engine_dep_fails(self):
        def mutate(t):
            p = Path(t) / "build.gradle.kts"
            p.write_text(p.read_text()
                         + '\nsubprojects {\n    dependencies {\n'
                         + '        implementation(libs.linphone.sdk)\n'
                         + '    }\n}\n')
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "build.gradle.kts", "subprojects")

    def test_root_plain_engine_dep_remains_note_passes(self):
        def mutate(t):
            p = Path(t) / "build.gradle.kts"
            p.write_text(p.read_text()
                         + '\ndependencies {\n'
                         + '    implementation(libs.linphone.sdk)\n}\n')
        result = self.run_guard(self.make_tree(mutate))
        self.assert_pass(result)
        self.assertIn("outside base closure", result.stdout)

    def test_apply_from_local_script_exit2(self):
        def mutate(t):
            p = Path(t) / "shell/build.gradle.kts"
            p.write_text(p.read_text()
                         + '\napply(from = "../shared.gradle")\n')
        result = self.run_guard(self.make_tree(mutate))
        self.assertEqual(result.returncode, 2,
                         result.stdout + result.stderr)
        self.assertIn("not inspected", result.stdout + result.stderr)

    def test_settings_project_dir_remap_exit2(self):
        def mutate(t):
            p = Path(t) / "settings.gradle.kts"
            p.write_text(p.read_text().replace(
                'include(":shell", ":shell-ui", ":shell-settings", ":core-model", ":ui")',
                'include(":shell", ":shell-ui", ":shell-settings", ":core-model", ":ui")\n'
                'project(":shell").projectDir = file("elsewhere")'))
        result = self.run_guard(self.make_tree(mutate))
        self.assertEqual(result.returncode, 2,
                         result.stdout + result.stderr)
        self.assertIn("projectDir", result.stdout + result.stderr)

    def test_sipengine_project_module_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation(project(":sipengine"))'))
        self.assert_fail(self.run_guard(tree),
                         "shell/build.gradle.kts", ":sipengine")

    # -- Google push artifacts (#19 slice 7): the free build stays Google-free --

    def test_google_firebase_direct_in_base_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation("com.google.firebase:firebase-messaging:24.0.0")'))
        self.assert_fail(self.run_guard(tree),
                         "shell/build.gradle.kts", "google",
                         "com.google.firebase")

    def test_google_gms_direct_in_base_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation("com.google.android.gms:play-services-base:18.0.0")'))
        self.assert_fail(self.run_guard(tree),
                         "shell/build.gradle.kts", "google",
                         "com.google.android.gms")

    def test_google_hidden_behind_innocent_alias_fails(self):
        def mutate(t):
            catalog = Path(t) / "gradle/libs.versions.toml"
            catalog.write_text(catalog.read_text().replace(
                "[plugins]",
                'innocent-push = { group = "com.google.firebase", '
                'name = "firebase-messaging", version = "1" }\n\n'
                "[plugins]"))
            append_dependency(t, "shell/build.gradle.kts",
                              "implementation(libs.innocent.push)")
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "shell/build.gradle.kts", "google",
                         "com.google.firebase")

    def test_google_find_library_hidden_alias_fails(self):
        def mutate(t):
            catalog = Path(t) / "gradle/libs.versions.toml"
            catalog.write_text(catalog.read_text().replace(
                "[plugins]",
                'hiddenpush = { group = "com.google.android.gms", '
                'name = "play-services-base", version = "1" }\n\n'
                "[plugins]"))
            append_dependency(t, "shell/build.gradle.kts",
                              'implementation(libs.findLibrary("hiddenpush").get())')
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "shell/build.gradle.kts", "google",
                         "com.google.android.gms")

    def test_google_val_binding_in_base_fails(self):
        def mutate(t):
            p = Path(t) / "shell/build.gradle.kts"
            p.write_text(p.read_text()
                         + '\nval hiddenPush = '
                         + '"com.google.firebase:firebase-messaging:1"\n'
                         + 'dependencies {\n    implementation(hiddenPush)\n}\n')
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "shell/build.gradle.kts", "google")

    def test_google_root_subprojects_dep_fails(self):
        def mutate(t):
            p = Path(t) / "build.gradle.kts"
            p.write_text(p.read_text()
                         + '\nsubprojects {\n    dependencies {\n'
                         + '        implementation("com.google.firebase:firebase-messaging:1")\n'
                         + '    }\n}\n')
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "build.gradle.kts", "subprojects", "google")

    def test_google_root_allprojects_dep_fails(self):
        def mutate(t):
            p = Path(t) / "build.gradle.kts"
            p.write_text(p.read_text()
                         + '\nallprojects {\n    dependencies {\n'
                         + '        implementation("com.google.android.gms:play-services-base:1")\n'
                         + '    }\n}\n')
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "build.gradle.kts", "allprojects", "google")

    def test_google_bom_platform_in_base_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation(platform("com.google.firebase:firebase-bom:32.0.0"))'))
        self.assert_fail(self.run_guard(tree),
                         "shell/build.gradle.kts", "google", "firebase-bom")

    def test_google_android_material_is_not_flagged(self):
        # Token scoping: com.google.android.material is a UI library, not a
        # push artifact. Only gms/firebase/gcm/embedded-fcm tokens count.
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation("com.google.android.material:material:1.11.0")'))
        self.assert_pass(self.run_guard(tree))

    def test_google_unknown_config_fails_closed(self):
        def mutate(t):
            p = Path(t) / "shell/build.gradle.kts"
            p.write_text(p.read_text()
                         + '\nconfigurations { create("bundled") }\n'
                         + 'dependencies {\n    bundled("com.google.firebase:firebase-messaging:1")\n}\n')
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "shell/build.gradle.kts", "google")

    def test_google_in_test_config_passes_with_note(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'testImplementation("com.google.firebase:firebase-messaging:1")'))
        result = self.run_guard(tree)
        self.assert_pass(result)
        # Assert the Google NOTE itself, not just declaration listing text
        # (ccpump defect on #670: these substrings passed with no Google logic).
        self.assertIn("Google artifact not in a shipping configuration",
                      result.stdout)
        self.assertIn("Google coordinate 'com.google.firebase:firebase-messaging:1'",
                      result.stdout)

    def test_google_outside_base_closure_is_a_note(self):
        # A GUARDED Google declaration in :app (outside the base closure,
        # the full engine app that is deliberately not the default base)
        # stays informational NOTE, exactly like its engine deps. The
        # guard is what keeps it out of the default build.
        def mutate(tree):
            p = Path(tree) / "app/build.gradle.kts"
            p.write_text(p.read_text() + (
                '\nif (providers.gradleProperty("googlePush").isPresent) {\n'
                "    dependencies {\n"
                '        implementation("com.google.firebase:firebase-messaging:1")\n'
                "    }\n"
                "}\n"))
        result = self.run_guard(self.make_tree(mutate))
        self.assert_pass(result)
        self.assertIn("outside base closure", result.stdout)
        # Google-specific confinement note, not just the coordinate text in
        # the declaration listing (ccpump defect on #670).
        self.assertIn("confined by a declaration guard", result.stdout)
        self.assertIn("Google coordinate 'com.google.firebase:firebase-messaging:1'",
                      result.stdout)

    def test_google_unguarded_in_app_fails(self):
        # Iceman check on #670: an UNGUARDED Google coordinate in :app
        # would ship in the default build; the old :app carve-out let it
        # pass as NOTE-only. It must FAIL like any other module.
        tree = self.make_tree(lambda t: append_dependency(
            t, "app/build.gradle.kts",
            'implementation("com.google.firebase:firebase-messaging:1")'))
        self.assert_fail(self.run_guard(tree),
                         "app/build.gradle.kts", "com.google.firebase")

    def test_google_project_module_in_base_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation(project(":feature-push-google"))'))
        self.assert_fail(self.run_guard(tree),
                         "shell/build.gradle.kts", ":feature-push-google")

    def test_google_push_aar_in_base_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation(files("libs/google-push.aar"))'))
        self.assert_fail(self.run_guard(tree),
                         "shell/build.gradle.kts", ".aar", "google")

    def test_embedded_fcm_distributor_in_base_fails(self):
        # UnifiedPush's FCM-backed distributor must never reach the free
        # build either: it is Google push wearing a UnifiedPush name.
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation("org.unifiedpush.android:embedded-fcm-distributor:1.0")'))
        self.assert_fail(self.run_guard(tree),
                         "shell/build.gradle.kts", "google")

    def test_transitive_google_in_base_library_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell-settings/build.gradle.kts",
            'implementation("com.google.firebase:firebase-messaging:1")'))
        self.assert_fail(self.run_guard(tree),
                         "shell-settings/build.gradle.kts",
                         ":shell -> :shell-ui -> :shell-settings", "google")

    def test_current_tree_has_no_google_violation(self):
        result = self.run_guard(ROOT)
        self.assert_pass(result)
        self.assertNotIn("VIOLATION", result.stdout)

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

    # -- Google (FCM) confinement: optional push module only ---------------

    def test_google_push_module_is_confined(self):
        result = self.run_guard(ROOT)
        self.assert_pass(result)
        self.assertIn("Google (FCM) artifacts confined to: "
                      ":feature-push-google", result.stdout)
        self.assertIn("confined to a module included only with "
                      "-PgooglePush", result.stdout)

    def test_google_include_outside_guard_fails(self):
        def mutate(tree):
            p = Path(tree) / "settings.gradle.kts"
            text = p.read_text()
            old = ('    if (googlePush) {\n'
                   '        include(":feature-push-google")\n'
                   '    }\n')
            self.assertIn(old, text)
            p.write_text(text.replace(old, "")
                         + '\ninclude(":feature-push-google")\n')
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         ":feature-push-google",
                         "not gated by a Gradle property")

    def test_google_app_dependency_unconditional_fails(self):
        def mutate(tree):
            p = Path(tree) / "app/build.gradle.kts"
            text = p.read_text()
            self.assertIn("if (googlePush) {", text)
            p.write_text(text.replace("if (googlePush) {", "if (true) {", 1))
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         ':feature-push-google',
                         "declared outside a -PgooglePush guard")

    def test_google_fdroid_combo_condition_weakened_fails(self):
        # #708: flipping the combo condition (== "true" -> != "true") lets
        # Google ON through an F-Droid build; the guard must flag it.
        def mutate(tree):
            p = Path(tree) / "settings.gradle.kts"
            text = p.read_text()
            old = 'providers.gradleProperty("fdroidWithoutAmr").orNull == "true"'
            self.assertIn(old, text)
            p.write_text(
                text.replace(old,
                             'providers.gradleProperty("fdroidWithoutAmr").orNull != "true"', 1))
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                          "F-Droid/Google combo guard")

    def test_google_fdroid_combo_guard_removed_fails(self):
        def mutate(tree):
            p = Path(tree) / "settings.gradle.kts"
            text = p.read_text()
            old = ('if (googlePush && providers.gradleProperty("fdroidWithoutAmr")'
                   '.orNull == "true") {\n'
                   '    throw org.gradle.api.GradleException(\n'
                   '        "-PgooglePush (bare/true) is incompatible with '
                   '-PfdroidWithoutAmr=true: " +\n'
                   '            "F-Droid builds must not bundle Firebase/GMS '
                   '(issue #708)"\n'
                   '    )\n'
                   '}\n')
            self.assertIn(old, text)
            p.write_text(text.replace(old, ""))
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                          "F-Droid/Google combo guard")

    def test_google_fdroid_combo_throw_neutered_fails(self):
        # seat 2/2 D4: condition + message kept but throw -> println must
        # still fail the guard (rejection neutered).
        def mutate(tree):
            p = Path(tree) / "settings.gradle.kts"
            text = p.read_text()
            old = ('    throw org.gradle.api.GradleException(\n'
                   '        "-PgooglePush (bare/true) is incompatible with '
                   '-PfdroidWithoutAmr=true: " +\n'
                   '            "F-Droid builds must not bundle Firebase/GMS '
                   '(issue #708)"\n'
                   '    )\n')
            self.assertIn(old, text)
            new = ('    println("-PgooglePush (bare/true) is incompatible with '
                   '-PfdroidWithoutAmr=true: " +\n'
                   '            "F-Droid builds must not bundle Firebase/GMS '
                   '(issue #708)")\n')
            p.write_text(text.replace(old, new, 1))
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                          "not throwing")

    def test_data_depending_on_push_android_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "data/build.gradle.kts",
            'implementation(project(":feature-push-android"))'))
        self.assert_fail(self.run_guard(tree),
                         ":data", ":feature-push-android", "push isolation")

    def test_feature_module_depending_on_push_android_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "feature-push-google/build.gradle.kts",
            'testImplementation(project(":feature-push-android"))'))
        self.assert_fail(self.run_guard(tree),
                         ":feature-push-google", ":feature-push-android",
                         "push isolation")

    def test_root_subprojects_push_android_fails(self):
        def mutate(tree):
            p = Path(tree) / "build.gradle.kts"
            p.write_text(p.read_text() + """
subprojects {
    dependencies {
        implementation(project(":feature-push-android"))
    }
}
""")
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "applies to every module", ":feature-push-android",
                         "push isolation")

    def test_app_depending_on_push_android_passes(self):
        # :app legitimately wires the adapter; the isolation rule allows it.
        tree = self.make_tree(lambda t: append_dependency(
            t, "app/build.gradle.kts",
            'implementation(project(":feature-push-android"))'))
        result = self.run_guard(tree)
        self.assert_pass(result)
        self.assertNotIn("push isolation", result.stdout)

    def test_google_when_constant_true_with_literal_mention_fails(self):
        # ccpump #727: branches replaced by constant true, the raw name
        # surviving only inside the throw string literal must NOT bind.
        def mutate(tree):
            for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
                p = Path(tree) / rel
                text = p.read_text()
                new, n = re.subn(
                    r"val googlePush = when \{.*?\n\}",
                    'val googlePush = when { true -> true '
                    'else -> throw org.gradle.api.GradleException('
                    '"Invalid -PgooglePush value \'$googlePushRaw\': x") }',
                    text, flags=re.S)
                self.assertEqual(n, 1, rel)
                p.write_text(new)
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         ":feature-push-google")

    def test_google_when_inverted_polarity_fails(self):
        # Dispatcher 13:37Z: an inverted when (null -> true, true/false
        # swapped) reads the property but with opposite polarity and
        # must NOT bind as a present-guard.
        def mutate(tree):
            for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
                p = Path(tree) / rel
                text = p.read_text()
                new, n = re.subn(r"(googlePushRaw == null -> )false",
                                 r"\g<1>true", text)
                self.assertEqual(n, 1, rel)
                new = new.replace(
                    'equals("true", ignoreCase = true) -> true',
                    'equals("true", ignoreCase = true) -> false')
                new = new.replace(
                    'equals("false", ignoreCase = true) -> false',
                    'equals("false", ignoreCase = true) -> true')
                p.write_text(new)
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         ":feature-push-google")

    def test_google_when_always_true_first_branch_fails(self):
        # ccpump r2 on #727: a prepended always-true branch makes the
        # canonical branches dead code and must NOT bind.
        def mutate(tree):
            for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
                p = Path(tree) / rel
                text = p.read_text()
                new = text.replace(
                    "googlePushRaw == null -> false",
                    "true -> true\n    googlePushRaw == null -> false", 1)
                self.assertNotEqual(new, text, rel)
                p.write_text(new)
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         ":feature-push-google")

    def test_google_when_notnull_true_branch_fails(self):
        # ccpump glyph r1 on #727 variant: `googlePushRaw != null ->
        # true` after the null branch turns =false/invalid ON.
        def mutate(tree):
            for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
                p = Path(tree) / rel
                text = p.read_text()
                new = text.replace(
                    "googlePushRaw == null -> false",
                    "googlePushRaw == null -> false\n"
                    "    googlePushRaw != null -> true", 1)
                self.assertNotEqual(new, text, rel)
                p.write_text(new)
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         ":feature-push-google")

    def test_google_when_isnotempty_true_branch_fails(self):
        # glyph variant: permissive catch-all before else turns
        # invalid values ON.
        def mutate(tree):
            for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
                p = Path(tree) / rel
                text = p.read_text()
                new = text.replace(
                    "    else -> throw",
                    "    googlePushRaw.isNotEmpty() -> true\n"
                    "    else -> throw", 1)
                self.assertNotEqual(new, text, rel)
                p.write_text(new)
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         ":feature-push-google")

    def test_google_when_else_accepts_fails(self):
        # ccpump r2: else -> true (invalid accepted, error string kept
        # in a comment) must NOT bind.
        def mutate(tree):
            for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
                p = Path(tree) / rel
                text = p.read_text()
                new = text.replace(
                    "else -> throw org.gradle.api.GradleException(",
                    "else -> true // throw org.gradle.api.GradleException(", 1)
                self.assertNotEqual(new, text, rel)
                p.write_text(new)
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         ":feature-push-google")

    def test_google_when_truthy_nonliteral_branch_fails(self):
        # ccpump r1 on #727: `isNotBlank() -> !false` accepts invalid
        # values as ON despite the canonical branches all being present.
        def mutate(tree):
            for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
                p = Path(tree) / rel
                text = p.read_text()
                new = text.replace(
                    "    else -> throw",
                    "    googlePushRaw.isNotBlank() -> !false\n"
                    "    else -> throw", 1)
                self.assertNotEqual(new, text, rel)
                p.write_text(new)
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         ":feature-push-google")

    def test_google_when_negated_empty_fails(self):
        # ccpump r1 on #727: `!googlePushRaw.isEmpty() -> true` contains
        # the canonical substring but inverts bare/false semantics.
        def mutate(tree):
            for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
                p = Path(tree) / rel
                text = p.read_text()
                new = text.replace(
                    "googlePushRaw.isEmpty() -> true",
                    "!googlePushRaw.isEmpty() -> true", 1)
                self.assertNotEqual(new, text, rel)
                p.write_text(new)
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         ":feature-push-google")

    def test_google_when_compound_result_fails(self):
        # ccpump r2 on #727: `== null -> false || true` turns absent ON
        # despite the first result token reading false.
        def mutate(tree):
            for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
                p = Path(tree) / rel
                text = p.read_text()
                new = text.replace(
                    "googlePushRaw == null -> false",
                    "googlePushRaw == null -> false || true", 1)
                self.assertNotEqual(new, text, rel)
                p.write_text(new)
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         ":feature-push-google")

    def test_google_coordinate_in_free_module_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "feature-push-android/build.gradle.kts",
            'implementation("com.google.firebase:firebase-messaging:26.0.3")'))
        self.assert_fail(self.run_guard(tree),
                         "feature-push-android",
                         "not gated by a Gradle property",
                         "com.google.firebase")

    def test_gms_coordinate_in_base_shell_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation("com.google.android.gms:play-services-basement:18.0.0")'))
        self.assert_fail(self.run_guard(tree),
                         "shell/build.gradle.kts", "com.google.android.gms")

    def test_google_catalog_alias_in_free_module_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "feature-push-android/build.gradle.kts",
            "implementation(libs.firebase.messaging)"))
        self.assert_fail(self.run_guard(tree),
                         "libs.firebase.messaging",
                         "com.google.firebase:firebase-messaging")

    # -- ML Kit (#834): Google ASR artifact confined to -PmlkitEngine ------

    def test_mlkit_dep_guarded_in_app_is_confined(self):
        # The real tree declares ML Kit only inside `if (mlkitEngine)`:
        # reported as confined, never a violation, and the guard names the
        # opt-in property.
        result = self.run_guard(ROOT)
        self.assert_pass(result)
        self.assertIn("-PmlkitEngine", result.stdout)
        self.assertIn("com.google.mlkit:genai-speech-recognition", result.stdout)

    def test_unguarded_mlkit_dep_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "app/build.gradle.kts",
            "implementation(libs.mlkit.genai.speech.recognition)"))
        self.assert_fail(self.run_guard(tree), "mlkit")

    def test_mlkit_coordinate_in_base_closure_fails(self):
        tree = self.make_tree(lambda t: append_dependency(
            t, "shell/build.gradle.kts",
            'implementation("com.google.mlkit:genai-speech-recognition:1.0.0-beta1")'))
        self.assert_fail(self.run_guard(tree), "com.google.mlkit")

    def test_mlkit_fdroid_combo_guard_missing_fails(self):
        def mutate(t):
            p = Path(t) / "settings.gradle.kts"
            text = p.read_text()
            new = text.replace(
                'if (mlkitEngine && providers.gradleProperty("fdroidWithoutAmr").orNull == "true")',
                "if (false)",
                1,
            )
            self.assertNotEqual(new, text)
            p.write_text(new)
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "ML Kit combo guard")

    def test_mlkit_enginefree_combo_guard_missing_fails(self):
        def mutate(t):
            p = Path(t) / "settings.gradle.kts"
            text = p.read_text()
            new = text.replace(
                'if (mlkitEngine && providers.gradleProperty("engineFree").isPresent)',
                "if (false)",
                1,
            )
            self.assertNotEqual(new, text)
            p.write_text(new)
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "ML Kit combo guard")

    # -- Moonshine (#834 K11): same confinement pinning --------------------

    def test_moonshine_fdroid_combo_guard_missing_fails(self):
        def mutate(t):
            p = Path(t) / "app/build.gradle.kts"
            text = p.read_text()
            new = text.replace(
                "if (moonshineEngine && fdroidWithoutAmr)",
                "if (false)",
                1,
            )
            self.assertNotEqual(new, text)
            p.write_text(new)
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "Moonshine combo guard")

    def test_moonshine_enginefree_combo_guard_flipped_fails(self):
        # K11 mutation: the token is still present, only the polarity flips.
        def mutate(t):
            p = Path(t) / "app/build.gradle.kts"
            text = p.read_text()
            new = text.replace(
                "if (moonshineEngine && engineFree)",
                "if (!moonshineEngine && engineFree)",
                1,
            )
            self.assertNotEqual(new, text)
            p.write_text(new)
        self.assert_fail(self.run_guard(self.make_tree(mutate)),
                         "Moonshine combo guard")


if __name__ == "__main__":
    unittest.main()
