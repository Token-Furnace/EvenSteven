"""Tests for check_engine_linphone.py (#22 engine module extraction).

Hermetic: tempfile copies of the real settings, Gradle and sources are
mutated only inside the copy; the real tree is also checked read-only.
"""

import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
CHK = HERE / "check_engine_linphone.py"
sys.path.insert(0, str(HERE))
import check_engine_linphone as eng  # noqa: E402
import _wiring_mutations as wiring  # noqa: E402

ENGINE = "engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"


def copy_tree(dest):
    dest = Path(dest)
    for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / rel, target)
    shutil.copytree(
        ROOT / "engine-linphone",
        dest / "engine-linphone",
        ignore=shutil.ignore_patterns("build"),
    )
    return dest


class EngineLinphoneBoundary(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = copy_tree(self._tmp.name)

    def assert_problem(self, needle):
        found = eng.problems(self.root)
        self.assertTrue(found, "mutation must fail the checker")
        self.assertTrue(any(needle in p for p in found), found)

    def assert_clean(self, needle):
        found = eng.problems(self.root)
        self.assertFalse(any(needle in p for p in found), found)

    def append(self, rel, text):
        p = self.root / rel
        p.write_text(p.read_text() + text)

    def test_real_tree_is_green(self):
        self.assertEqual(eng.problems(ROOT), [])

    def test_copied_tree_is_green(self):
        self.assertEqual(eng.problems(self.root), [])

    def test_cli_exit_zero_on_real_tree(self):
        r = subprocess.run(
            [sys.executable, "-B", str(CHK), "--root", str(ROOT)],
            capture_output=True, text=True,
        )
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("0 violation(s)", r.stdout)

    # --- source purity -----------------------------------------------------

    def test_android_import_stays_green(self):
        # Assert the whole checker stays silent (ccpump #813 defect 4: the
        # previous needle named a message this checker never emits).
        self.append(ENGINE, "\nimport android.media.AudioManager\n")
        self.assertEqual(eng.problems(self.root), [])

    def test_androidx_import_fails(self):
        self.append(ENGINE, "\nimport androidx.compose.ui.Modifier\n")
        self.assert_problem("AndroidX import")

    def test_indented_androidx_import_fails(self):
        self.append(ENGINE, "\n\timport androidx.compose.ui.Modifier\n")
        self.assert_problem("AndroidX import")

    def test_compose_reference_fails(self):
        self.append(ENGINE, "\nval ui = composeLayout()\n")
        self.assert_problem("compose reference")

    def test_composable_annotation_needs_androidx_import_fails(self):
        self.append(ENGINE, "\nimport androidx.compose.runtime.Composable\nval c = @Composable fun() {}\n")
        self.assert_problem("AndroidX import")

    def test_app_layer_import_fails(self):
        self.append(ENGINE, "\nimport org.evensteven.phone.telecom.CellularCallManager\n")
        self.assert_problem("app-layer import")

    def test_indented_app_layer_import_fails(self):
        self.append(ENGINE, "\n\timport org.evensteven.phone.ui.settings.SettingsScreen\n")
        self.assert_problem("app-layer import")

    def test_space_indented_app_layer_import_fails(self):
        self.append(ENGINE, "\n    import org.evensteven.phone.data.SipDataStore\n")
        self.assert_problem("app-layer import")

    def test_network_app_layer_import_fails(self):
        self.append(ENGINE, "\nimport org.evensteven.phone.network.Tailnet\n")
        self.assert_problem("app-layer import")

    def test_remote_app_layer_import_fails(self):
        self.append(ENGINE, "\nimport org.evensteven.phone.remote.RemoteSupport\n")
        self.assert_problem("app-layer import")

    def test_sms_app_layer_import_fails(self):
        self.append(ENGINE, "\nimport org.evensteven.phone.sms.SmsRelay\n")
        self.assert_problem("app-layer import")

    def test_i18n_app_layer_import_fails(self):
        self.append(ENGINE, "\nimport org.evensteven.phone.i18n.Strings\n")
        self.assert_problem("app-layer import")

    def test_push_app_layer_import_fails(self):
        self.append(ENGINE, "\nimport org.evensteven.phone.push.PushRelay\n")
        self.assert_problem("app-layer import")

    def test_messaging_app_layer_import_fails(self):
        self.append(ENGINE, "\nimport org.evensteven.phone.messaging.MmsRelay\n")
        self.assert_problem("app-layer import")

    def test_service_app_layer_import_fails(self):
        self.append(ENGINE, "\nimport org.evensteven.phone.service.CellularCallManager\n")
        self.assert_problem("app-layer import")

    def test_data_app_layer_import_fails(self):
        self.append(ENGINE, "\nimport org.evensteven.phone.data.CallDataStore\n")
        self.assert_problem("app-layer import")

    # --- engine/native absence --------------------------------------------

    def test_baresip_token_in_module_fails(self):
        self.append(ENGINE, "\n// org.evensteven.phone.sip.baresip.BaresipSipEngine leak\n")
        self.assert_problem("engine/native reference 'org.evensteven.phone.sip.baresip'")

    def test_tutpro_token_in_module_fails(self):
        self.append(ENGINE, "\n// com.tutpro.evil leak\n")
        self.assert_problem("engine/native reference 'com.tutpro'")

    def test_system_load_call_in_module_kotlin_fails(self):
        self.append(ENGINE, '\nval l = System.load("/tmp/liblinphone.so")\n')
        self.assert_problem("'System.load('")

    def test_system_load_library_not_matched_by_system_load_call(self):
        self.append(ENGINE, '\nval l = System.loadLibrary("linphone")\n')
        found = eng.problems(self.root)
        self.assertFalse(any("'System.load('" in p for p in found), found)

    def test_loadlibrary_token_in_module_kotlin_fails(self):
        self.append(ENGINE, '\nval l = System.loadLibrary("linphone")\n')
        self.assert_problem("engine/native reference 'loadLibrary'")

    # --- build shape -------------------------------------------------------

    def test_missing_android_library_fails(self):
        p = self.root / "engine-linphone/build.gradle.kts"
        p.write_text(p.read_text().replace("alias(libs.plugins.android.library)", "// removed"))
        self.assert_problem("missing com.android.library")

    def test_missing_kotlin_android_fails(self):
        p = self.root / "engine-linphone/build.gradle.kts"
        p.write_text(p.read_text().replace("alias(libs.plugins.kotlin.android)", "// removed"))
        self.assert_problem("missing kotlin.android")

    def test_wrong_namespace_fails(self):
        p = self.root / "engine-linphone/build.gradle.kts"
        p.write_text(p.read_text().replace('namespace = "org.evensteven.phone.sip"', 'namespace = "org.evensteven.phone.linphone"'))
        self.assert_problem("namespace is not org.evensteven.phone.sip")

    def test_wrong_compilesdk_fails(self):
        p = self.root / "engine-linphone/build.gradle.kts"
        p.write_text(p.read_text().replace("compileSdk = 36", "compileSdk = 35"))
        self.assert_problem("compileSdk is not 36")

    def test_wrong_minsdk_fails(self):
        p = self.root / "engine-linphone/build.gradle.kts"
        p.write_text(p.read_text().replace("minSdk = 30", "minSdk = 21"))
        self.assert_problem("minSdk is not 30")

    def test_android_application_shape_fails(self):
        p = self.root / "engine-linphone/build.gradle.kts"
        p.write_text(p.read_text().replace("alias(libs.plugins.android.library)", "alias(libs.plugins.android.application)"))
        self.assert_problem("com.android.application")

    def test_unwhitelisted_project_dependency_fails(self):
        self.append(
            "engine-linphone/build.gradle.kts",
            '\ndependencies {\n    implementation(project(":data"))\n}\n',
        )
        self.assert_problem("not whitelisted")

    def test_missing_linphone_sdk_declaration_fails(self):
        p = self.root / "engine-linphone/build.gradle.kts"
        p.write_text(p.read_text().replace("api(libs.linphone.sdk) {", "api(libs.other.sdk) {"))
        self.assert_problem("no longer declares libs.linphone.sdk")

    def test_missing_firebase_exclude_fails(self):
        p = self.root / "engine-linphone/build.gradle.kts"
        p.write_text(p.read_text().replace('exclude(group = "com.google.firebase")', ""))
        self.assert_problem('missing exclude(group = "com.google.firebase")')

    def test_missing_gms_exclude_fails(self):
        p = self.root / "engine-linphone/build.gradle.kts"
        p.write_text(p.read_text().replace('exclude(group = "com.google.android.gms")', ""))
        self.assert_problem('missing exclude(group = "com.google.android.gms")')

    def test_compose_in_module_build_fails(self):
        b = self.root / "engine-linphone/build.gradle.kts"
        b.write_text(b.read_text(encoding="utf-8") + "\ncompose { }\n", encoding="utf-8")
        self.assert_problem("forbidden 'compose'")

    def test_aar_in_module_build_fails(self):
        b = self.root / "engine-linphone/build.gradle.kts"
        b.write_text(b.read_text(encoding="utf-8") + '\nimplementation(files("libs/leak.aar"))\n', encoding="utf-8")
        self.assert_problem("forbidden '.aar'")

    def test_native_dsl_jnilibs_srcdir_in_module_build_fails(self):
        b = self.root / "engine-linphone/build.gradle.kts"
        b.write_text(b.read_text(encoding="utf-8") + "\njniLibs.srcDir(\"../leak\")\n", encoding="utf-8")
        self.assert_problem("native DSL 'jniLibs.srcDir'")

    def test_native_dsl_externalnativebuild_in_module_build_fails(self):
        b = self.root / "engine-linphone/build.gradle.kts"
        b.write_text(b.read_text(encoding="utf-8") + "\nexternalNativeBuild { cmake { } }\n", encoding="utf-8")
        self.assert_problem("native DSL 'externalNativeBuild'")

    def test_native_dsl_ndkbuild_in_module_build_fails(self):
        b = self.root / "engine-linphone/build.gradle.kts"
        b.write_text(b.read_text(encoding="utf-8") + "\nndkBuild { path = 'x' }\n", encoding="utf-8")
        self.assert_problem("native DSL 'ndkBuild'")

    def test_native_dsl_prefab_in_module_build_fails(self):
        b = self.root / "engine-linphone/build.gradle.kts"
        b.write_text(b.read_text(encoding="utf-8") + "\nprefab { }\n", encoding="utf-8")
        self.assert_problem("native DSL 'prefab'")

    # --- wiring ------------------------------------------------------------

    def test_missing_settings_include_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(p.read_text().replace('        include(":engine-linphone")\n', ""))
        self.assert_problem("does not include :engine-linphone at all")

    def test_unguarded_settings_include_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(
            p.read_text().replace(
                'if (!providers.gradleProperty("engineFree").isPresent) {',
                "if (true) {",
            )
        )
        self.assert_problem("without the engineFree guard")

    def test_missing_app_dependency_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace('implementation(project(":engine-linphone"))', "")
        )
        self.assert_problem('no longer declares project(":engine-linphone")')

    def test_unguarded_app_dependency_fails(self):
        self.unwrap_engine_free_guard()
        self.assert_problem("not guarded by if (!engineFree)")

    # --- wiring mutations, structural (#831) -------------------------------
    # Helpers live in _wiring_mutations.py (shared with test_engine_free.py):
    # exact-text anchors go stale when the guard body changes, so the guard
    # and the dependency statements are located by structure instead.

    APP_BUILD = "app/build.gradle.kts"
    ENGINE_LINPHONE_PROJECT = (
        r"""project\(\s*(?:path\s*=\s*)?["']:engine-linphone["']"""
    )

    def app_build_text(self):
        return (self.root / self.APP_BUILD).read_text()

    def set_app_build(self, text):
        (self.root / self.APP_BUILD).write_text(text)

    def unwrap_engine_free_guard(self):
        """Remove the if (!engineFree) wrapper: every dep stays, unguarded."""
        self.set_app_build(
            wiring.unwrap_guard(self.app_build_text(), self.ENGINE_LINPHONE_PROJECT)
        )

    def move_statement_out_of_guard(self, pattern, needle):
        """Move one dependency statement from inside the guard to just after
        its closing brace; the statement text (exclude block included) is kept."""
        self.set_app_build(
            wiring.move_statement_out_of_guard(self.app_build_text(), pattern)
        )
        self.assert_problem(needle)

    # --- anti-resurrection -------------------------------------------------

    def resurrect(self, rel, text):
        p = self.root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(text)

    def test_resurrected_engine_in_app_fails(self):
        self.resurrect(
            "app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt",
            "package org.evensteven.phone.sip\n\nclass LinphoneEngine\n",
        )
        self.assert_problem("moved type still declared in app: LinphoneEngine")

    def test_resurrected_engine_in_enginefull_fails(self):
        self.resurrect(
            "app/src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt",
            "package org.evensteven.phone.sip\n\nclass LinphoneEngine\n",
        )
        self.assert_problem("moved type still declared in app: LinphoneEngine")

    def test_missing_engine_in_module_fails(self):
        p = self.root / ENGINE
        p.write_text(p.read_text().replace("class LinphoneEngine", "class LinphoneEngineRenamed"))
        self.assert_problem("no longer declares class LinphoneEngine")

    # --- ServiceLoader registration ---------------------------------------

    def test_module_service_missing_registration_fails(self):
        p = self.root / eng.MODULE_SERVICE
        p.write_text("# emptied\n")
        self.assert_problem("must register exactly")

    def test_module_service_duplicate_registration_fails(self):
        p = self.root / eng.MODULE_SERVICE
        p.write_text(f"{eng.LINPHONE_PROVIDER}\n{eng.LINPHONE_PROVIDER}\n")
        self.assert_problem("must register exactly")

    def test_module_service_wrong_provider_fails(self):
        p = self.root / eng.MODULE_SERVICE
        p.write_text("org.evensteven.phone.sip.baresip.BaresipSipEngineFactoryProvider\n")
        self.assert_problem("must register exactly")

    def test_module_service_missing_file_fails(self):
        (self.root / eng.MODULE_SERVICE).unlink()
        self.assert_problem(f"missing {eng.MODULE_SERVICE}")

    # --- module tests stay host-runnable ----------------------------------

    def test_module_test_org_linphone_fails(self):
        bad = self.root / "engine-linphone/src/test/kotlin/org/evensteven/phone/sip/SdkTest.kt"
        bad.parent.mkdir(parents=True, exist_ok=True)
        bad.write_text(
            "package org.evensteven.phone.sip\nimport org.linphone.core.Core\n",
            encoding="utf-8",
        )
        self.assert_problem("module test references org.linphone")

    def test_module_test_fqcn_org_linphone_fails(self):
        bad = self.root / "engine-linphone/src/test/kotlin/org/evensteven/phone/sip/FqcnTest.kt"
        bad.parent.mkdir(parents=True, exist_ok=True)
        bad.write_text(
            "package org.evensteven.phone.sip\nval c = org.linphone.core.Core::class.java\n",
            encoding="utf-8",
        )
        self.assert_problem("module test references org.linphone")

    # --- audit holes: throwaway-copy mutations exit 1 VIOLATION -------------

    def smuggle_app_main(self, text):
        p = self.root / "app/src/main/java/org/evensteven/phone/sip/AuditSmuggle.kt"
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text("package org.evensteven.phone.sip\n\n" + text + "\n", encoding="utf-8")

    def assert_cli_violation(self, needle):
        r = subprocess.run(
            [sys.executable, "-B", str(CHK), "--root", str(self.root)],
            capture_output=True, text=True,
        )
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("VIOLATION", r.stdout)
        self.assertIn(needle, r.stdout)

    # C) reflection/string smuggle of the linphone engine FQCN in app sources
    def test_c_reflection_provider_smuggle_app_main_fails(self):
        self.smuggle_app_main('val p = Class.forName("org.evensteven.phone.sip.LinphoneSipEngineFactoryProvider")\n')
        self.assert_problem("linphone engine smuggle")
        self.assert_cli_violation("LinphoneSipEngineFactoryProvider")

    def test_c_string_provider_smuggle_app_main_fails(self):
        self.smuggle_app_main('val s = "org.evensteven.phone.sip.LinphoneSipEngineFactoryProvider"\n')
        self.assert_problem("linphone engine smuggle")

    def test_c_fqcn_engine_call_smuggle_app_main_fails(self):
        self.smuggle_app_main("val e = org.evensteven.phone.sip.LinphoneEngine(context)\n")
        self.assert_problem("linphone engine smuggle")

    def test_c_classforname_org_evensteven_app_main_fails(self):
        self.smuggle_app_main('val c = Class.forName("org.evensteven.phone.sip.LinphoneEngine")\n')
        self.assert_problem("linphone engine smuggle")

    def test_c_smuggle_in_app_test_always_compiled_fails(self):
        bad = self.root / "app/src/test/java/org/evensteven/phone/sip/AuditTest.kt"
        bad.parent.mkdir(parents=True, exist_ok=True)
        bad.write_text(
            "package org.evensteven.phone.sip\n"
            'val p = Class.forName("org.evensteven.phone.sip.LinphoneSipEngineFactoryProvider")\n',
            encoding="utf-8",
        )
        self.assert_problem("linphone engine smuggle")

    def test_c_smuggle_in_app_test_java_fails(self):
        bad = self.root / "app/src/test/java/org/evensteven/phone/sip/AuditTest.java"
        bad.parent.mkdir(parents=True, exist_ok=True)
        bad.write_text(
            "package org.evensteven.phone.sip;\n"
            'public class AuditTest { String s = "LinphoneEngine("; }\n',
            encoding="utf-8",
        )
        self.assert_problem("linphone engine smuggle")

    def test_c_allowlisted_provider_path_string_stays_green(self):
        bad = self.root / "app/src/test/java/org/evensteven/phone/sip/PathPinTest.kt"
        bad.parent.mkdir(parents=True, exist_ok=True)
        bad.write_text(
            "package org.evensteven.phone.sip\nval f = File(\n"
            '    "../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneSipEngineFactoryProvider.kt"\n)\n',
            encoding="utf-8",
        )
        self.assert_clean("linphone engine smuggle")

    def test_c_allowlisted_contains_engine_call_stays_green(self):
        bad = self.root / "app/src/test/java/org/evensteven/phone/service/PinTest.kt"
        bad.parent.mkdir(parents=True, exist_ok=True)
        bad.write_text(
            "package org.evensteven.phone.service\n"
            'val pin1 = linphone.contains("LinphoneEngine(")\n'
            "val pin2 = app.contains('LinphoneEngine(')\n",
            encoding="utf-8",
        )
        self.assert_clean("linphone engine smuggle")

    # J2) every settings include must sit inside the guard
    def test_j2_second_unguarded_settings_include_fails(self):
        self.append("settings.gradle.kts", '\ninclude(":engine-linphone")\n')
        self.assert_problem("without the engineFree guard")
        self.assert_cli_violation("without the engineFree guard")

    def test_j2_settings_include_after_closing_brace_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(
            p.read_text().replace(
                "        include(\":engine-baresip\")\n"
                "        include(\":engine-linphone\")\n"
                "    }",
                "        include(\":engine-baresip\")\n"
                "    }\n"
                '    include(":engine-linphone")',
            )
        )
        self.assert_problem("without the engineFree guard")

    def test_j2_settings_include_in_comment_ignored_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(p.read_text().replace('include(":engine-linphone")', '// include(":engine-linphone")'))
        self.assert_problem("does not include :engine-linphone at all")

    # K2) dep just after the guard closing brace is not contained
    def test_k2_dep_after_guard_closing_brace_fails(self):
        self.move_statement_out_of_guard(
            r'implementation\(\s*project\(\s*(?:path\s*=\s*)?["\']:engine-linphone["\']',
            "not guarded by if (!engineFree)",
        )
        self.assert_cli_violation("not guarded by if (!engineFree)")

    # #831: the patched-AAR file dependency is the SDK's classpath entry too
    def test_k2_patched_aar_dep_after_guard_closing_brace_fails(self):
        self.move_statement_out_of_guard(
            r"implementation\(\s*files\(\s*patchLinphoneAar\s*\)\s*\)",
            "patched Linphone AAR dependency is not guarded",
        )

    def test_patched_aar_dep_missing_fails(self):
        text = self.app_build_text()
        m = re.search(r"^\s*implementation\(files\(patchLinphoneAar\)\)\n", text, re.M)
        self.assertIsNotNone(m)
        self.set_app_build(text[:m.start()] + text[m.end():])
        self.assert_problem("no longer ships the patched Linphone AAR")

    def test_patched_aar_dep_unguarded_fails(self):
        self.unwrap_engine_free_guard()
        self.assert_problem("patched Linphone AAR dependency is not guarded")

    def test_patched_aar_dep_provider_get_outside_guard_fails(self):
        self.append(
            "app/build.gradle.kts",
            "\n    implementation(files(linphonePatchedAar.get()))\n",
        )
        self.assert_problem("patched Linphone AAR dependency is not guarded")

    def test_literal_linphone_aar_path_outside_guard_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\n    implementation(files("build/patched-linphone/linphone-sdk-android.aar"))\n',
        )
        self.assert_problem("patched Linphone AAR dependency is not guarded")

    def test_nonliteral_project_dependency_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\n    val linphoneModule = ":engine-linphone"\n'
            "    implementation(project(linphoneModule))\n",
        )
        self.assert_problem("cannot resolve to a literal path")

    def test_direct_linphone_coordinate_outside_guard_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\n    implementation("org.linphone:linphone-sdk-android:5.4.0")\n',
        )
        self.assert_problem("carries the Linphone SDK coordinate")

    def test_upstream_config_coordinate_stays_green(self):
        # The linphoneUpstream holder is patchLinphoneAar's input, not an app dep.
        self.assert_clean("carries the Linphone SDK coordinate")

    def test_typesafe_engine_accessor_outside_guard_fails(self):
        self.append(
            "app/build.gradle.kts",
            "\n    implementation(projects.engineLinphone)\n",
        )
        self.assert_problem("projects.engineLinphone dependency is not guarded")

    def test_engine_free_binding_tampered_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace(
                'providers.gradleProperty("engineFree").isPresent', "false", 1
            )
        )
        self.assert_problem("engineFree is not the trusted")

    def test_k2_second_unguarded_dep_fails(self):
        self.append("app/build.gradle.kts", '\n    implementation(project(":engine-linphone"))\n')
        self.assert_problem("not guarded by if (!engineFree)")

    # ccpump #813 defects 1-3 ---------------------------------------------
    def test_project_path_kwarg_unguarded_dep_fails(self):
        self.append("app/build.gradle.kts", '\n    implementation(project(path = ":engine-linphone"))\n')
        self.assert_problem("not guarded by if (!engineFree)")

    def test_project_path_kwarg_unwhitelisted_dep_fails(self):
        self.append("engine-linphone/build.gradle.kts", '\n    implementation(project(path = ":data"))\n')
        self.assert_problem("not whitelisted")

    def test_weakened_guard_condition_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(p.read_text().replace("if (!engineFree) {", "if (!engineFree || true) {"))
        self.assert_problem("not guarded by if (!engineFree)")

    def test_braceless_guard_then_unguarded_include_fails(self):
        p = self.root / "settings.gradle.kts"
        text = p.read_text()
        text = text.replace(
            'if (!providers.gradleProperty("engineFree").isPresent) {',
            'if (!providers.gradleProperty("engineFree").isPresent) include(":engine-baresip")',
        ).replace('include(":engine-linphone")', 'include(":engine-linphone")\ninclude(":engine-linphone")', 1)
        # first include stays (now outside any brace guard on its own line);
        # the braceless guard covers only the baresip statement line.
        p.write_text(text)
        self.assert_problem("without the engineFree guard")

    def test_allman_brace_dep_stays_guarded(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(p.read_text().replace("    if (!engineFree) {", "    if (!engineFree)\n    {"))
        self.assertEqual(eng.problems(self.root), [])

    # ccpump #813 c2 defects 1,3 ------------------------------------------
    def test_commented_out_excludes_fail(self):
        p = self.root / "engine-linphone/build.gradle.kts"
        text = p.read_text()
        text = text.replace(
            'exclude(group = "com.google.firebase")',
            '// exclude(group = "com.google.firebase")',
        ).replace(
            'exclude(group = "com.google.android.gms")',
            '// exclude(group = "com.google.android.gms")',
        )
        p.write_text(text)
        self.assert_problem("linphone.sdk AAR missing")

    def test_whitespace_include_unguarded_fails(self):
        self.append("settings.gradle.kts", '\ninclude (":engine-linphone")\n')
        self.assert_problem("without the engineFree guard")

    # ccpump #813 bc2191e3 defects 2-4 -------------------------------------
    def test_brace_in_string_does_not_extend_guard(self):
        p = self.root / "settings.gradle.kts"
        text = p.read_text()
        text = text.replace(
            '        include(":engine-baresip")\n        include(":engine-linphone")\n    }',
            '        include(":engine-baresip")\n        println("{")\n    }\n    include(":engine-linphone")',
        )
        p.write_text(text)
        self.assert_problem("without the engineFree guard")

    def test_decl_mention_in_comment_stays_clean(self):
        note = self.root / "app/src/main/java/org/evensteven/phone/sip/MigrationNote.kt"
        note.parent.mkdir(parents=True, exist_ok=True)
        note.write_text(
            "package org.evensteven.phone.sip\n\n// class LinphoneEngine moved to :engine-linphone\n"
        )
        self.assertEqual(eng.problems(self.root), [])

    def test_block_comment_compose_word_stays_clean(self):
        self.append(ENGINE, "\n/* no compose here */\n")
        self.assertEqual(eng.problems(self.root), [])

    # ccpump #813 c2-r2 defects 1-3 ----------------------------------------
    def test_commented_plugin_mention_does_not_satisfy(self):
        p = self.root / "engine-linphone/build.gradle.kts"
        text = p.read_text()
        text = text.replace("alias(libs.plugins.android.library)", "// com.android.library mentioned only")
        p.write_text(text)
        self.assert_problem("missing com.android.library")

    def test_androidx_word_in_comment_stays_clean(self):
        self.append(ENGINE, "\n/* androidx mentioned in a comment */\n")
        self.assertEqual(eng.problems(self.root), [])

    def test_braceless_allman_include_stays_guarded(self):
        p = self.root / "settings.gradle.kts"
        text = p.read_text()
        old = (
            '    if (!providers.gradleProperty("engineFree").isPresent) {\n'
            '        include(":engine-baresip")\n'
            '        include(":engine-linphone")\n'
            '    }'
        )
        new = (
            '    if (!providers.gradleProperty("engineFree").isPresent) {\n'
            '        include(":engine-baresip")\n'
            '    }\n'
            '    if (!providers.gradleProperty("engineFree").isPresent)\n'
            '        include(":engine-linphone")'
        )
        self.assertIn(old, text)
        p.write_text(text.replace(old, new))
        self.assertEqual(eng.problems(self.root), [])

    # ccpump #813 c2-r1 defects 1-3 ----------------------------------------
    def test_raw_string_spoof_does_not_satisfy_build_shape(self):
        p = self.root / "engine-linphone/build.gradle.kts"
        text = p.read_text()
        text = text.replace(
            'namespace = "org.evensteven.phone.sip"',
            'namespace = "org.evensteven.phone.wrong"',
        ).replace('exclude(group = "com.google.firebase")', "").replace(
            'exclude(group = "com.google.android.gms")', ""
        )
        text += (
            '\nval note = """namespace = "org.evensteven.phone.sip" '
            'exclude(group = "com.google.firebase") '
            'exclude(group = "com.google.android.gms")"""\n'
        )
        p.write_text(text)
        self.assert_problem("namespace is not org.evensteven.phone.sip")

    def test_java_source_leak_fails(self):
        leak = self.root / "engine-linphone/src/main/java/org/evensteven/phone/sip/Leak.java"
        leak.parent.mkdir(parents=True, exist_ok=True)
        leak.write_text(
            "package org.evensteven.phone.sip;\n"
            "import androidx.compose.ui.Modifier;\n"
            "class Leak { void f() { System.loadLibrary(\"x\"); } }\n"
        )
        self.assert_problem("AndroidX import")

    def test_resurrected_java_class_fails(self):
        self.resurrect(
            "app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.java",
            "package org.evensteven.phone.sip;\n\npublic class LinphoneEngine {}\n",
        )
        self.assert_problem("still declared in app")

    def test_resurrected_internal_class_fails(self):
        self.resurrect(
            "app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt",
            "package org.evensteven.phone.sip\n\ninternal class LinphoneEngine\n",
        )
        self.assert_problem("still declared in app")

    # I2) module test scan covers .java too
    def test_i2_module_test_java_org_linphone_fails(self):
        bad = self.root / "engine-linphone/src/test/java/org/evensteven/phone/sip/SdkSmuggle.java"
        bad.parent.mkdir(parents=True, exist_ok=True)
        bad.write_text(
            "package org.evensteven.phone.sip;\nimport org.linphone.core.Core;\n",
            encoding="utf-8",
        )
        self.assert_problem("module test references org.linphone")

    def test_i2_module_test_java_fqcn_token_fails(self):
        bad = self.root / "engine-linphone/src/test/java/org/evensteven/phone/sip/FqcnSmuggle.java"
        bad.parent.mkdir(parents=True, exist_ok=True)
        bad.write_text(
            "package org.evensteven.phone.sip;\npublic class F { org.linphone.core.Core c; }\n",
            encoding="utf-8",
        )
        self.assert_problem("module test references org.linphone")

    # E) native-DSL comment mentions stay green, real blocks still violate
    def test_e_native_dsl_comment_mentions_stay_green(self):
        b = self.root / "engine-linphone/build.gradle.kts"
        b.write_text(
            b.read_text(encoding="utf-8")
            + "\n// externalNativeBuild { cmake { } } comment\n"
            + "/* ndkBuild too */\n"
            + "// prefab and jniLibs.srcDir mentions\n",
            encoding="utf-8",
        )
        found = eng.problems(self.root)
        self.assertFalse(any("native DSL" in p for p in found), found)

    def test_e_native_dsl_nested_block_comment_stays_green(self):
        b = self.root / "engine-linphone/build.gradle.kts"
        b.write_text(
            b.read_text(encoding="utf-8") + "\n/* outer /* prefab */ still comment */\n",
            encoding="utf-8",
        )
        found = eng.problems(self.root)
        self.assertFalse(any("native DSL" in p for p in found), found)

    def test_e_native_dsl_trailing_comment_mention_stays_green(self):
        b = self.root / "engine-linphone/build.gradle.kts"
        b.write_text(
            b.read_text(encoding="utf-8") + "\nval keep = 1 // externalNativeBuild mention\n",
            encoding="utf-8",
        )
        found = eng.problems(self.root)
        self.assertFalse(any("native DSL" in p for p in found), found)

    def test_e_native_dsl_real_block_nested_still_fails(self):
        b = self.root / "engine-linphone/build.gradle.kts"
        b.write_text(
            b.read_text(encoding="utf-8") + "\nandroid { externalNativeBuild { cmake { } } }\n",
            encoding="utf-8",
        )
        self.assert_problem("native DSL 'externalNativeBuild'")


if __name__ == "__main__":
    unittest.main(verbosity=2)
