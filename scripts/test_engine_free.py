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

    def test_missing_linphone_service_registration_fails(self):
        p = self.root / eng.LINPHONE_SERVICE
        p.write_text(f"{eng.BARESIP_PROVIDER}\n")
        self.assert_problem("does not register")

    def test_missing_baresip_service_registration_fails(self):
        p = self.root / eng.LINPHONE_SERVICE
        p.write_text(f"{eng.LINPHONE_PROVIDER}\n")
        self.assert_problem("does not register")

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
        dup.write_text((self.root / eng.LINPHONE_SERVICE).read_text(), encoding="utf-8")
        self.assert_problem("duplicate provider service outside engineFull/resources")

    def test_libbaresip_so_under_jnilibs_fails(self):
        so = self.root / "app/src/main/jniLibs/arm64-v8a/libbaresip.so"
        so.parent.mkdir(parents=True, exist_ok=True)
        so.write_bytes(b"fake")
        self.assert_problem("native creep libbaresip under jniLibs")

    def test_unguarded_jniLibs_srcDir_fails(self):
        self.append("app/build.gradle.kts", '\njniLibs.srcDir("../leaked-jni")\n')
        self.assert_problem("jniLibs.srcDir outside the baresipNative guard")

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
        engine = self.root / "app/src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt"
        self.append(
            str(engine.relative_to(self.root)),
            "\nimport org.evensteven.phone.service.CellularCallManager\n",
        )
        self.assert_problem("engineFull reverse-layer import")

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


if __name__ == "__main__":
    unittest.main(verbosity=2)
