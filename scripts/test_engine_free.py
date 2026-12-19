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


if __name__ == "__main__":
    unittest.main(verbosity=2)
