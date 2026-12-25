"""Tests for check_engine_free.py (issue #25).

Hermetic: tempfile copies of the real settings, Gradle, provider resources
and manifest overlay are mutated only inside the copy; the real tree is
also checked read-only.
"""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
CHK = HERE / "check_engine_free.py"
sys.path.insert(0, str(HERE))
import check_engine_free as eng  # noqa: E402
import _wiring_mutations as wiring  # noqa: E402

APP_MAIN_APP = "app/src/main/java/org/evensteven/phone/EvenStevenApp.kt"


def copy_tree(dest):
    dest = Path(dest)
    for rel in (
        "settings.gradle.kts",
        "app/build.gradle.kts",
        "app/proguard-rules.pro",
        APP_MAIN_APP,
    ):
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / rel, target)
    for rel in ("app/src/engineFull", "app/src/engineFree"):
        shutil.copytree(
            ROOT / rel,
            dest / rel,
            ignore=shutil.ignore_patterns("build"),
        )
    shutil.copytree(
        ROOT / "engine-linphone",
        dest / "engine-linphone",
        ignore=shutil.ignore_patterns("build"),
    )
    return dest


class EngineFreeBoundary(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = copy_tree(self._tmp.name)

    def assert_problem(self, needle):
        found = eng.problems(self.root)
        self.assertTrue(found, "mutation must fail the checker")
        self.assertTrue(any(needle in p for p in found), found)

    def append(self, rel, text):
        p = self.root / rel
        p.write_text(p.read_text() + text)

    APP_BUILD = "app/build.gradle.kts"

    def move_statement_out_of_guard(self, pattern, needle):
        """Structural mutation (#831): exact-text anchors go stale when the
        guard body changes; _wiring_mutations locates the statement instead."""
        p = self.root / self.APP_BUILD
        p.write_text(wiring.move_statement_out_of_guard(p.read_text(), pattern))
        self.assert_problem(needle)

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

    def test_unguarded_settings_include_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(
            p.read_text().replace(
                'if (!providers.gradleProperty("engineFree").isPresent) {',
                "if (true) {",
            ).replace(
                "    // Issue #25: an engine-free build drops the baresip engine module; the\n"
                "    // app then discovers no SIP provider and SIP surfaces stay unavailable.\n"
                "    // Presence selects the variant, mirroring the shellOnly guard above.\n",
                "",
            )
        )
        self.assert_problem("without the engineFree guard")

    def test_linphone_import_in_app_main_fails(self):
        self.append(APP_MAIN_APP, "\nimport org.linphone.core.Core\n")
        self.assert_problem("org.linphone import outside engineFull")

    def test_baresip_import_in_app_main_fails(self):
        self.append(APP_MAIN_APP, "\nimport org.evensteven.phone.sip.baresip.BaresipSipEngine\n")
        self.assert_problem(":engine-baresip import outside engineFull")

    def test_module_service_missing_linphone_registration_fails(self):
        p = self.root / eng.MODULE_SERVICE
        p.write_text(f"{eng.BARESIP_PROVIDER}\n")
        self.assert_problem("must register exactly")

    def test_module_service_duplicate_linphone_registration_fails(self):
        p = self.root / eng.MODULE_SERVICE
        p.write_text(f"{eng.LINPHONE_PROVIDER}\n{eng.LINPHONE_PROVIDER}\n")
        self.assert_problem("must register exactly")

    def test_app_service_missing_baresip_registration_fails(self):
        p = self.root / eng.APP_SERVICE
        p.write_text("")
        self.assert_problem("must register exactly")

    def test_app_service_registers_linphone_provider_fails(self):
        p = self.root / eng.APP_SERVICE
        p.write_text(f"{eng.BARESIP_PROVIDER}\n{eng.LINPHONE_PROVIDER}\n")
        self.assert_problem("must NOT register the linphone provider")

    def test_unguarded_engine_full_source_dir_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace(
                "            if (!engineFree) {\n"
                "                // Issue #25: engine adapters live in a separate source tree.\n"
                "                // Added only for engine builds: Kotlin source sets do not\n"
                "                // reliably honor AndroidSourceDirectorySet excludes, so an\n"
                "                // engine-free build must never see these files at all.\n"
                '                java.srcDir("src/engineFull/java")\n'
                '                resources.srcDir("src/engineFull/resources")\n'
                "            }",
                '            java.srcDir("src/engineFull/java")\n'
                '            resources.srcDir("src/engineFull/resources")',
            )
        )
        self.assert_problem("not guarded by if (!engineFree)")

    def test_missing_buildconfig_field_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace(
                '        buildConfigField("boolean", "ENGINE_FREE", engineFree.toString())\n',
                "",
            )
        )
        self.assert_problem("BuildConfig ENGINE_FREE")

    def test_manifest_overlay_must_disable_service(self):
        p = self.root / eng.ENGINE_FREE_MANIFEST
        p.write_text(
            p.read_text().replace('android:enabled="false"', 'android:enabled="true"')
        )
        self.assert_problem("does not disable")

    def test_engine_import_in_always_compiled_test_fails(self):
        # ccpump defect 1 on #549: app/src/test compiles in both variants,
        # so engine-only imports there break -PengineFree test compilation.
        bad = self.root / "app/src/test/java/org/evensteven/phone/sip/BadTest.kt"
        bad.parent.mkdir(parents=True, exist_ok=True)
        bad.write_text(
            "package org.evensteven.phone.sip\n"
            "import org.evensteven.phone.sip.baresip.BaresipSipEngine\n",
            encoding="utf-8",
        )
        self.assert_problem("always-compiled test source")

    def test_missing_proguard_keep_rule_fails(self):
        p = self.root / "app/proguard-rules.pro"
        p.write_text(
            p.read_text().replace(
                "-keep class * implements org.evensteven.phone.sip.SipEngineFactoryProvider { *; }",
                "",
            )
        )
        self.assert_problem("keep rule")

    # --- issue #21 acceptance B regression shapes (scripts/check_engine_free.py) ---

    def test_tab_indented_linphone_import_fails(self):
        self.append(APP_MAIN_APP, "\n\timport org.linphone.core.Core\n")
        self.assert_problem("org.linphone import outside engineFull")

    def test_tab_indented_baresip_import_fails(self):
        self.append(APP_MAIN_APP, "\n\timport org.evensteven.phone.sip.baresip.BaresipSipEngine\n")
        self.assert_problem(":engine-baresip import outside engineFull")

    def test_fqcn_without_import_in_app_main_fails(self):
        self.append(APP_MAIN_APP, "\nval c = org.linphone.core.Core::class.java\n")
        self.assert_problem("org.linphone reference outside engineFull")

    def test_fqcn_without_import_baresip_in_app_main_fails(self):
        self.append(
            APP_MAIN_APP,
            "\nval p = org.evensteven.phone.sip.baresip.BaresipSipEngineFactoryProvider::class.java\n",
        )
        self.assert_problem(":engine-baresip reference outside engineFull")

    def test_reflection_string_fqcn_fails(self):
        self.append(APP_MAIN_APP, '\nval c = Class.forName("org.linphone.core.Core")\n')
        self.assert_problem("org.linphone reference outside engineFull")

    def test_fqcn_without_import_in_always_compiled_test_fails(self):
        bad = self.root / "app/src/test/java/org/evensteven/phone/sip/FqcnTest.kt"
        bad.parent.mkdir(parents=True, exist_ok=True)
        bad.write_text(
            "package org.evensteven.phone.sip\n\nval c = org.linphone.core.Core::class.java\n",
            encoding="utf-8",
        )
        self.assert_problem("org.linphone reference in always-compiled test source")

    def test_duplicate_provider_service_outside_enginefull_fails(self):
        dup = (
            self.root
            / "app/src/main/resources/META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider"
        )
        dup.parent.mkdir(parents=True, exist_ok=True)
        dup.write_text((self.root / eng.APP_SERVICE).read_text(), encoding="utf-8")
        self.assert_problem("duplicate provider service outside allowed roots")

    def test_duplicate_linphone_provider_service_outside_module_fails(self):
        dup = (
            self.root
            / "app/src/main/resources/META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider"
        )
        dup.parent.mkdir(parents=True, exist_ok=True)
        dup.write_text(f"{eng.LINPHONE_PROVIDER}\n", encoding="utf-8")
        self.assert_problem("duplicate provider service outside allowed roots")

    # ccpump #813 c1 parity: containment must match check_engine_linphone.
    def test_weakened_guard_condition_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(p.read_text().replace("if (!engineFree) {", "if (!engineFree || true) {"))
        self.assert_problem("not guarded by if (!engineFree)")

    def test_inverted_settings_guard_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(
            p.read_text().replace(
                'if (!providers.gradleProperty("engineFree").isPresent) {',
                'if (providers.gradleProperty("engineFree").isPresent) {',
            )
        )
        self.assert_problem("without the engineFree guard")

    def test_braceless_guard_swallow_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(
            p.read_text().replace(
                'if (!providers.gradleProperty("engineFree").isPresent) {',
                'if (!providers.gradleProperty("engineFree").isPresent) include(":engine-baresip")',
            )
        )
        self.assert_problem("without the engineFree guard")

    def test_allman_guard_stays_guarded(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(
            p.read_text().replace(
                'if (!providers.gradleProperty("engineFree").isPresent) {',
                'if (!providers.gradleProperty("engineFree").isPresent)\n{',
            )
        )
        self.assertEqual(eng.problems(self.root), [])

    def test_brace_in_string_does_not_extend_guard(self):
        p = self.root / "settings.gradle.kts"
        text = p.read_text()
        text = text.replace(
            '        include(":engine-baresip")\n        include(":engine-linphone")\n    }',
            '        println("{")\n    }\n    include(":engine-baresip")\n        include(":engine-linphone")\n    }',
        )
        p.write_text(text)
        self.assert_problem("without the engineFree guard")

    def test_generated_build_service_copy_ignored(self):
        # ccpump #813 c1: post-build intermediates copies must not trip.
        gen = (
            self.root
            / "app/build/intermediates/java_res/debug/processDebugJavaRes/out"
            / "META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider"
        )
        gen.parent.mkdir(parents=True, exist_ok=True)
        gen.write_text(f"{eng.LINPHONE_PROVIDER}\n", encoding="utf-8")
        self.assertEqual(eng.problems(self.root), [])

    def test_unguarded_module_linphone_sdk_declaration_fails(self):
        p = self.root / "engine-linphone/build.gradle.kts"
        p.write_text(
            p.read_text().replace(
                'if (!providers.gradleProperty("engineFree").isPresent) {',
                "if (true) {",
            )
        )
        self.assert_problem("not guarded by the engineFree-absence guard")

    def test_app_declares_linphone_sdk_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\n    implementation(libs.linphone.sdk)\n',
        )
        self.assert_problem("must not declare libs.linphone.sdk")

    def test_libbaresip_so_under_jnilibs_fails(self):
        so = self.root / "app/src/main/jniLibs/arm64-v8a/libbaresip.so"
        so.parent.mkdir(parents=True, exist_ok=True)
        so.write_bytes(b"fake")
        self.assert_problem("native creep libbaresip under jniLibs")

    def test_unguarded_jniLibs_srcDir_fails(self):
        self.append("app/build.gradle.kts", '\njniLibs.srcDir("../leaked-jni")\n')
        self.assert_problem("jniLibs.srcDir outside the baresipNative/nemotronNpu guard")

    def test_unguarded_native_cmake_path_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\nexternalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }\n',
        )
        self.assert_problem("native CMake path is not guarded by !engineFree")

    def test_guarded_native_cmake_path_passes(self):
        self.append(
            "app/build.gradle.kts",
            '\nif (!engineFree && tapNative) {\n'
            '    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }\n'
            '}\n',
        )
        self.assertNotIn(
            "native CMake path is not guarded by !engineFree",
            "\n".join(eng.problems(self.root)),
        )

    def test_polarity_flipped_native_cmake_guard_fails(self):
        # K11 mutation: the token is still present, but the polarity is wrong.
        self.append(
            "app/build.gradle.kts",
            '\nif (engineFree) {\n'
            '    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }\n'
            '}\n',
        )
        self.assert_problem("native CMake path is not guarded by !engineFree")

    def test_moonshine_aar_outside_its_guard_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\nimplementation("ai.moonshine:moonshine-voice:0.1.6")\n',
        )
        self.assert_problem("ai.moonshine:moonshine-voice is not guarded by if (moonshineEngine)")

    def test_moonshine_import_in_main_fails(self):
        self.append(
            APP_MAIN_APP,
            "\nimport ai.moonshine.voice.Transcriber\n",
        )
        self.assert_problem("ai.moonshine import outside moonshineFull")

    def test_moonshine_compile_only_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\nif (moonshineEngine) { compileOnly(libs.moonshine.voice) }\n',
        )
        self.assert_problem("smuggles Moonshine through compileOnly")

    def test_flipped_moonshine_combo_guard_fails(self):
        text = (self.root / "app/build.gradle.kts").read_text(encoding="utf-8")
        flipped = text.replace(
            "if (moonshineEngine && fdroidWithoutAmr) {",
            "if (!moonshineEngine && fdroidWithoutAmr) {",
        )
        assert flipped != text
        (self.root / "app/build.gradle.kts").write_text(flipped, encoding="utf-8")
        self.assert_problem("does not reject -PmoonshineEngine with -PfdroidWithoutAmr=true")

    def test_pickfirst_libbaresip_fails(self):
        self.append("app/build.gradle.kts", '\npickFirsts += listOf("lib/arm64-v8a/libbaresip.so")\n')
        self.assert_problem("packaging pickFirst mentions libbaresip")

    def test_system_load_call_in_app_main_fails(self):
        self.append(APP_MAIN_APP, '\nval l = System.load("/tmp/libbaresip.so")\n')
        self.assert_problem("System.load(")

    def test_system_load_library_not_matched_by_system_load_call(self):
        self.append(APP_MAIN_APP, '\nval l = System.loadLibrary("baresip")\n')
        found = eng.problems(self.root)
        self.assertFalse(any("System.load(" in p for p in found), found)

    def test_enginefull_reverse_layer_import_fails(self):
        engine = self.root / "app/src/engineFull/java/org/evensteven/phone/sip/baresip/BaresipSipEngineFactoryProvider.kt"
        self.append(
            str(engine.relative_to(self.root)),
            "\nimport org.evensteven.phone.service.CellularCallManager\n",
        )
        self.assert_problem("engineFull reverse-layer import")

    def test_module_reverse_layer_import_fails(self):
        module = (
            self.root
            / "engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"
        )
        self.append(
            str(module.relative_to(self.root)),
            "\nimport org.evensteven.phone.service.CellularCallManager\n",
        )
        self.assert_problem("engine-linphone reverse-layer import")

    def test_engine_kind_enum_branch_outside_allowlist_fails(self):
        self.append(APP_MAIN_APP, '\nfun f(k: Any) { if (k == SipEngineKind.BARESIP) {} }\n')
        self.assert_problem("engine-kind branch above the port SipEngineKind.BARESIP")

    def test_engine_kind_linphone_enum_branch_outside_allowlist_fails(self):
        self.append(APP_MAIN_APP, '\nfun f(k: Any) { if (k == SipEngineKind.LINPHONE) {} }\n')
        self.assert_problem("engine-kind branch above the port SipEngineKind.LINPHONE")

    def test_quoted_baresip_equality_fails(self):
        self.append(APP_MAIN_APP, '\nfun f(k: String) { if (k == "BARESIP") {} }\n')
        self.assert_problem('engine-kind branch above the port "BARESIP"')

    def test_quoted_linphone_equality_fails(self):
        self.append(APP_MAIN_APP, '\nfun f(k: String) { if (k == "LINPHONE") {} }\n')
        self.assert_problem('engine-kind branch above the port "LINPHONE"')

    def test_lowercase_quoted_engine_kind_stays_green(self):
        self.append(APP_MAIN_APP, '\nfun f(k: String) { if (k == "baresip") {} }\n')
        found = eng.problems(self.root)
        self.assertFalse(any("engine-kind branch" in p for p in found), found)

    # --- audit holes: throwaway-copy mutations exit 1 VIOLATION -------------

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
        self.append(APP_MAIN_APP, '\nval p = Class.forName("org.evensteven.phone.sip.LinphoneSipEngineFactoryProvider")\n')
        self.assert_problem("linphone engine smuggle")
        self.assert_cli_violation("LinphoneSipEngineFactoryProvider")

    def test_c_string_provider_smuggle_app_main_fails(self):
        self.append(APP_MAIN_APP, '\nval s = "org.evensteven.phone.sip.LinphoneSipEngineFactoryProvider"\n')
        self.assert_problem("linphone engine smuggle")

    def test_c_fqcn_engine_call_smuggle_app_main_fails(self):
        self.append(APP_MAIN_APP, "\nval e = org.evensteven.phone.sip.LinphoneEngine(context)\n")
        self.assert_problem("linphone engine smuggle")

    def test_c_classforname_org_evensteven_app_main_fails(self):
        self.append(APP_MAIN_APP, '\nval c = Class.forName("org.evensteven.phone.sip.LinphoneEngine")\n')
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

    def test_c_allowlisted_shapes_stay_green(self):
        bad = self.root / "app/src/test/java/org/evensteven/phone/service/PinTest.kt"
        bad.parent.mkdir(parents=True, exist_ok=True)
        bad.write_text(
            "package org.evensteven.phone.service\nval f = File(\n"
            '    "../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneSipEngineFactoryProvider.kt"\n)\n'
            'val pin1 = linphone.contains("LinphoneEngine(")\n',
            encoding="utf-8",
        )
        found = eng.problems(self.root)
        self.assertFalse(any("linphone engine smuggle" in p for p in found), found)

    # J2) every settings include must sit inside the guard
    def test_j2_second_unguarded_baresip_settings_include_fails(self):
        self.append("settings.gradle.kts", '\ninclude(":engine-baresip")\n')
        self.assert_problem("without the engineFree guard")
        self.assert_cli_violation("without the engineFree guard")

    def test_j2_baresip_settings_include_after_closing_brace_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(
            p.read_text().replace(
                "        include(\":engine-baresip\")\n"
                "        include(\":engine-linphone\")\n"
                "    }",
                "        include(\":engine-linphone\")\n"
                "    }\n"
                '    include(":engine-baresip")',
            )
        )
        self.assert_problem("without the engineFree guard")

    # K2) deps just after the guard closing brace are not contained
    def test_k2_baresip_dep_after_guard_closing_brace_fails(self):
        self.move_statement_out_of_guard(
            r'implementation\(\s*project\(\s*(?:path\s*=\s*)?["\']:engine-baresip["\']',
            ":engine-baresip dependency is not guarded",
        )
        self.assert_cli_violation(":engine-baresip dependency is not guarded")

    def test_k2_linphone_dep_after_guard_closing_brace_fails(self):
        self.move_statement_out_of_guard(
            r'implementation\(\s*project\(\s*(?:path\s*=\s*)?["\']:engine-linphone["\']',
            ":engine-linphone dependency is not guarded",
        )
        self.assert_cli_violation(":engine-linphone dependency is not guarded")

    def test_k2_second_unguarded_dep_fails(self):
        self.append("app/build.gradle.kts", '\n    implementation(project(":engine-baresip"))\n')
        self.assert_problem(":engine-baresip dependency is not guarded")

    def test_k2_srcdir_after_guard_closing_brace_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace(
                '                java.srcDir("src/engineFull/java")\n'
                '                resources.srcDir("src/engineFull/resources")\n'
                "            }",
                "            }\n"
                '            java.srcDir("src/engineFull/java")\n'
                '            resources.srcDir("src/engineFull/resources")',
            )
        )
        self.assert_problem("src/engineFull/java is not guarded")

    # I2-class always-compiled app test .java still scanned for engine imports
    def test_i2class_app_test_java_org_linphone_import_fails(self):
        bad = self.root / "app/src/test/java/org/evensteven/phone/sip/BadJava.java"
        bad.parent.mkdir(parents=True, exist_ok=True)
        bad.write_text(
            "package org.evensteven.phone.sip;\nimport org.linphone.core.Core;\n",
            encoding="utf-8",
        )
        self.assert_problem("always-compiled test source")

    # E) native-DSL comment mentions stay green outside the baresipNative guard
    def test_e_jnilibs_comment_mention_stays_green(self):
        self.append("app/build.gradle.kts", '\n// jniLibs.srcDir("../leaked") comment\n/* jniLibs.srcDir("x") */\n')
        found = eng.problems(self.root)
        self.assertFalse(any("jniLibs.srcDir outside" in p for p in found), found)

    def test_e_jnilibs_real_unguarded_still_fails(self):
        self.append("app/build.gradle.kts", '\njniLibs.srcDir("../leaked")\n')
        self.assert_problem("jniLibs.srcDir outside the baresipNative/nemotronNpu guard")

    # --- #25 audit false negatives (2026-12-20 triple-check) -----------------

    def test_second_unguarded_baresip_dep_path_form_fails(self):
        # project(path = ":engine-baresip") spelled the same module dependency
        # the exact-form scan missed; a second unguarded dep passed 0 violations.
        self.append(
            "app/build.gradle.kts",
            '\nimplementation(project(path = ":engine-baresip"))\n',
        )
        self.assert_problem(":engine-baresip dependency is not guarded")

    def test_second_unguarded_linphone_dep_path_form_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\nimplementation(project(path = ":engine-linphone"))\n',
        )
        self.assert_problem(":engine-linphone dependency is not guarded")

    def test_unguarded_typesafe_baresip_accessor_fails(self):
        self.append("app/build.gradle.kts", '\nimplementation(projects.engineBaresip)\n')
        self.assert_problem(":engine-baresip dependency is not guarded")

    def test_unguarded_typesafe_linphone_accessor_fails(self):
        self.append("app/build.gradle.kts", '\nimplementation(projects.engineLinphone)\n')
        self.assert_problem(":engine-linphone dependency is not guarded")

    def test_unresolvable_project_call_fails(self):
        self.append("app/build.gradle.kts", '\nimplementation(project(engineModulePath))\n')
        self.assert_problem("cannot resolve to a literal path")

    def test_direct_maven_linphone_coordinate_dep_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\nimplementation("org.linphone:linphone-sdk-android:5.3.9")\n',
        )
        self.assert_problem("carries the Linphone SDK coordinate outside the engineFree guard")

    def test_linphone_coordinate_inside_absence_guard_stays_green(self):
        self.append(
            "app/build.gradle.kts",
            '\nif (!engineFree) {\n'
            '    implementation("org.linphone:linphone-sdk-android:5.3.9")\n'
            "}\n",
        )
        found = eng.problems(self.root)
        self.assertFalse(
            any("carries the Linphone SDK coordinate" in p for p in found), found
        )

    def test_unguarded_enginefull_resources_srcdir_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace(
                '                java.srcDir("src/engineFull/java")\n'
                '                resources.srcDir("src/engineFull/resources")\n'
                "            }",
                '                java.srcDir("src/engineFull/java")\n'
                "            }\n"
                '            resources.srcDir("src/engineFull/resources")',
            )
        )
        self.assert_problem("src/engineFull/resources is not guarded")

    def test_unguarded_enginefulltest_srcdir_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace(
                '                java.srcDir("src/engineFullTest/java")\n'
                "            }",
                "            }\n"
                '            java.srcDir("src/engineFullTest/java")',
            )
        )
        self.assert_problem("src/engineFullTest/java is not guarded")

    def test_unguarded_enginefree_manifest_overlay_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace(
                '        variant.sources.manifests.addStaticManifestFile("src/engineFree/AndroidManifest.xml")\n'
                "    }",
                "    }\n"
                '        variant.sources.manifests.addStaticManifestFile("src/engineFree/AndroidManifest.xml")',
            )
        )
        self.assert_problem(
            "src/engineFree/AndroidManifest.xml overlay is not registered inside the if (engineFree) guard"
        )

    def test_flipped_polarity_manifest_overlay_guard_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\nif (!engineFree) {\n'
            '    variant.sources.manifests.addStaticManifestFile("src/engineFree/AndroidManifest.xml")\n'
            "}\n",
        )
        self.assert_problem(
            "src/engineFree/AndroidManifest.xml overlay is not registered inside the if (engineFree) guard"
        )

    def test_guarded_manifest_overlay_stays_green(self):
        self.append(
            "app/build.gradle.kts",
            '\nif (engineFree) {\n'
            '    variant.sources.manifests.addStaticManifestFile("src/engineFree/AndroidManifest.xml")\n'
            "}\n",
        )
        found = eng.problems(self.root)
        self.assertFalse(
            any(
                "src/engineFree/AndroidManifest.xml overlay is not registered" in p
                for p in found
            ),
            found,
        )

    # --- round 2: concat / backtick evasions and FP regressions ---------------

    def test_concat_headed_project_dep_baresip_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\nimplementation(project(":engine-" + "baresip"))\n',
        )
        self.assert_problem("cannot resolve to a literal path")

    def test_concat_headed_project_dep_linphone_path_form_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\nimplementation(project(path = ":engine-" + "linphone"))\n',
        )
        self.assert_problem("cannot resolve to a literal path")

    def test_unguarded_backtick_typesafe_baresip_fails(self):
        self.append("app/build.gradle.kts", "\nimplementation(projects.`engineBaresip`)\n")
        self.assert_problem(":engine-baresip dependency is not guarded")

    def test_unguarded_backtick_typesafe_linphone_fails(self):
        self.append("app/build.gradle.kts", "\nimplementation(projects.`engineLinphone`)\n")
        self.assert_problem(":engine-linphone dependency is not guarded")

    def test_guarded_backtick_typesafe_stays_green(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace(
                'implementation(project(":engine-baresip"))',
                "implementation(projects.`engineBaresip`)",
                1,
            )
        )
        found = eng.problems(self.root)
        self.assertFalse(
            any("projects accessor" in p for p in found), found
        )
        self.assertFalse(
            any("no longer declares project" in p for p in found), found
        )

    def test_concat_linphone_coordinate_dep_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\nimplementation("org.linphone:" + "linphone-sdk-android:5.3.9")\n',
        )
        self.assert_problem("carries the Linphone SDK coordinate outside the engineFree guard")

    def test_linphone_exclude_form_stays_green(self):
        self.append(
            "app/build.gradle.kts",
            '\nexclude(group = "org.linphone", module = "linphone-sdk-android")\n',
        )
        found = eng.problems(self.root)
        self.assertFalse(
            any("carries the Linphone SDK coordinate" in p for p in found), found
        )

    def test_holder_nested_parens_stays_green(self):
        p = self.root / "app/build.gradle.kts"
        text = p.read_text()
        old = 'linphoneUpstream("org.linphone:linphone-sdk-android:${libs.versions.linphone.get()}")'
        assert text.count(old) == 1
        p.write_text(
            text.replace(
                old,
                'linphoneUpstream(files("a.jar"), "org.linphone:linphone-sdk-android:5.3.9")',
            )
        )
        found = eng.problems(self.root)
        self.assertFalse(
            any("carries the Linphone SDK coordinate" in p for p in found), found
        )

    def test_holder_concat_inside_stays_green(self):
        p = self.root / "app/build.gradle.kts"
        text = p.read_text()
        old = 'linphoneUpstream("org.linphone:linphone-sdk-android:${libs.versions.linphone.get()}")'
        assert text.count(old) == 1
        p.write_text(
            text.replace(
                old,
                'linphoneUpstream(files("a.jar"), "org.linphone:" + "linphone-sdk-android:5.3.9")',
            )
        )
        found = eng.problems(self.root)
        self.assertFalse(
            any("carries the Linphone SDK coordinate" in p for p in found), found
        )

    def test_split_enginefull_resources_dep_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\nresources.srcDir("src/engineFull/" + "resources")\n',
        )
        self.assert_problem("src/engineFull/resources is not guarded")

    def test_split_enginefulltest_dep_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\njava.srcDir("src/engineFullTest/" + "java")\n',
        )
        self.assert_problem("src/engineFullTest/java is not guarded")

    def test_split_manifest_overlay_dep_fails(self):
        self.append(
            "app/build.gradle.kts",
            '\naddStaticManifestFile("src/engineFree/AndroidManifest" + ".xml")\n',
        )
        self.assert_problem(
            "src/engineFree/AndroidManifest.xml overlay is not registered inside the if (engineFree) guard"
        )

    def test_guarded_split_source_sets_stay_green(self):
        p = self.root / "app/build.gradle.kts"
        text = p.read_text()
        old = (
            '                java.srcDir("src/engineFull/java")\n'
            '                resources.srcDir("src/engineFull/resources")\n'
        )
        assert text.count(old) == 1
        p.write_text(
            text.replace(
                old,
                '                java.srcDir("src/engineFull/" + "java")\n'
                '                resources.srcDir("src/engineFull/" + "resources")\n',
            )
        )
        text = p.read_text()
        old2 = 'java.srcDir("src/engineFullTest/java")'
        assert text.count(old2) == 1
        p.write_text(text.replace(old2, 'java.srcDir("src/engineFullTest/" + "java")'))
        text = p.read_text()
        old3 = 'variant.sources.manifests.addStaticManifestFile("src/engineFree/AndroidManifest.xml")'
        assert text.count(old3) == 1
        p.write_text(
            text.replace(
                old3,
                'variant.sources.manifests.addStaticManifestFile("src/engineFree/AndroidManifest" + ".xml")',
            )
        )
        found = eng.problems(self.root)
        self.assertFalse(any("is not guarded by if (!engineFree)" in p for p in found), found)
        self.assertFalse(
            any("overlay is not registered inside" in p for p in found), found
        )
        self.assertFalse(any("does not add src/engineFull/java" in p for p in found), found)
        self.assertFalse(
            any("does not register the engineFree manifest overlay" in p for p in found), found
        )

    def test_guarded_spaced_project_form_stays_green(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace(
                'implementation(project(":engine-baresip"))',
                'implementation(project ( ":engine-baresip" ))',
                1,
            )
        )
        found = eng.problems(self.root)
        self.assertFalse(
            any("cannot resolve to a literal path" in p for p in found), found
        )
        self.assertFalse(any("no longer declares project" in p for p in found), found)

    def test_guarded_spaced_path_form_linphone_stays_green(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace(
                'implementation(project(":engine-linphone")) {',
                'implementation(project ( path = ":engine-linphone" ) ) {',
                1,
            )
        )
        found = eng.problems(self.root)
        self.assertFalse(
            any("cannot resolve to a literal path" in p for p in found), found
        )

    def test_guarded_settings_include_path_form_stays_green(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(
            p.read_text().replace(
                '        include(":engine-baresip")\n',
                '        include(path = ":engine-baresip")\n',
                1,
            )
        )
        self.assertEqual(eng.problems(self.root), [])

    def test_unguarded_settings_include_path_form_fails(self):
        self.append("settings.gradle.kts", '\ninclude(path = ":engine-baresip")\n')
        self.assert_problem("without the engineFree guard")


if __name__ == "__main__":
    unittest.main(verbosity=2)
