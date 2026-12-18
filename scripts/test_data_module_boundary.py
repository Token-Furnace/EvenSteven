"""Tests for check_data_module.py (#15 :data slice).

Hermetic: tempfile copies of the real settings, Gradle and :data sources
are mutated only inside the copy; the real tree is also checked read-only.
Each mutation must genuinely fail `problems`.
"""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
CHK = HERE / "check_data_module.py"
sys.path.insert(0, str(HERE))
import check_data_module as data_mod  # noqa: E402

HISTORY_SNAPSHOT = "data/src/main/kotlin/org/evensteven/phone/data/HistorySnapshot.kt"


def copy_tree(dest):
    dest = Path(dest)
    for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / rel, target)
    shutil.copytree(ROOT / "data", dest / "data")
    for rel in (
        "app/src/main/java/org/evensteven/phone/data",
        "app/src/test/java/org/evensteven/phone/data",
    ):
        shutil.copytree(ROOT / rel, dest / rel)
    return dest


class DataModuleBoundary(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = copy_tree(self._tmp.name)

    def assert_problem(self, needle):
        found = data_mod.problems(self.root)
        self.assertTrue(found, "mutation must fail the checker")
        self.assertTrue(any(needle in p for p in found), found)

    def append(self, rel, text):
        p = self.root / rel
        p.write_text(p.read_text() + text)

    def test_real_tree_is_green(self):
        self.assertEqual(data_mod.problems(ROOT), [])

    def test_copied_tree_is_green(self):
        self.assertEqual(data_mod.problems(self.root), [])

    def test_cli_exit_zero_on_real_tree(self):
        r = subprocess.run(
            [sys.executable, "-B", str(CHK), str(ROOT)],
            capture_output=True,
            text=True,
        )
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("0 violation(s)", r.stdout)

    def test_android_import_fails(self):
        self.append(HISTORY_SNAPSHOT, "\nimport android.os.Build\n")
        self.assert_problem("Android import")

    def test_androidx_import_fails(self):
        self.append(HISTORY_SNAPSHOT, "\nimport androidx.compose.runtime.Immutable\n")
        self.assert_problem("AndroidX import")

    def test_app_layer_import_fails(self):
        self.append(HISTORY_SNAPSHOT, "\nimport org.evensteven.phone.ui.Foo\n")
        self.assert_problem("app-layer reference")

    def test_app_project_dependency_fails(self):
        self.append(
            "data/build.gradle.kts",
            '\ndependencies {\n    implementation(project(":app"))\n}\n',
        )
        self.assert_problem("forbidden project")

    def test_android_library_plugin_fails(self):
        p = self.root / "data/build.gradle.kts"
        p.write_text(p.read_text().replace("`java-library`", "`com.android.library`"))
        self.assert_problem("java-library")

    def test_missing_app_dependency_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(p.read_text().replace('implementation(project(":data"))', ""))
        self.assert_problem("app/build.gradle.kts does not depend on :data")

    def test_missing_settings_include_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(p.read_text().replace('include(":data")', ""))
        self.assert_problem("settings.gradle.kts does not include :data")

    def test_resurrected_moved_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/data/HistorySnapshot.kt"
        p.write_text("package org.evensteven.phone.data\n")
        self.assert_problem("moved file still in app")

    def test_missing_history_snapshot_declaration_fails(self):
        p = self.root / HISTORY_SNAPSHOT
        p.write_text(p.read_text().replace("class HistorySnapshot", "class HistoryRemoved"))
        self.assert_problem("no longer declares")


    def test_resurrected_system_call_log_mapper_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/data/SystemCallLogMapper.kt"
        p.write_text("package org.evensteven.phone.data\n")
        self.assert_problem("moved file still in app")

    def test_redeclared_caller_label_key_in_app_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"
        p.write_text(p.read_text() + "\nfun callerLabelKey(raw: String): String = raw\n")
        self.assert_problem("moved declaration still in app")

    def test_missing_system_call_log_mapper_declaration_fails(self):
        p = self.root / "data/src/main/kotlin/org/evensteven/phone/data/SystemCallLogMapper.kt"
        p.write_text(p.read_text().replace("object SystemCallLogMapper", "object SystemCallLogMapperRemoved"))
        self.assert_problem("no longer declares")

    def test_org_json_dependency_fails(self):
        self.append(
            "data/build.gradle.kts",
            '\ndependencies {\n    implementation("org.json:json:20240303")\n}\n',
        )
        self.assert_problem("org.json")

    def test_moved_test_back_in_app_fails(self):
        p = self.root / "app/src/test/java/org/evensteven/phone/data/SystemCallLogMapperTest.kt"
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text("package org.evensteven.phone.data\n")
        self.assert_problem("moved test still in app")


    def test_resurrected_recording_consent_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/data/RecordingConsent.kt"
        p.write_text("package org.evensteven.phone.data\n")
        self.assert_problem("moved file still in app")

    def test_missing_migrate_call_log_declaration_fails(self):
        p = self.root / "data/src/main/kotlin/org/evensteven/phone/data/CallLogMigration.kt"
        p.write_text(p.read_text().replace("fun migrateCallLog", "fun migrateCallLogRemoved"))
        self.assert_problem("no longer declares")


    def test_resurrected_sim_eligibility_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/data/SimEligibility.kt"
        p.write_text("package org.evensteven.phone.data\n")
        self.assert_problem("moved file still in app")


    def test_redeclared_bound_sim_line_in_app_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/data/SimRepository.kt"
        p.write_text(p.read_text() + "\ndata class BoundSimLine<T>(val descriptor: Int)\n")
        self.assert_problem("moved declaration still in app")


    def test_resurrected_settings_snapshot_mapper_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/data/SettingsSnapshotMapper.kt"
        p.write_text("package org.evensteven.phone.data\n")
        self.assert_problem("moved file still in app")

    def test_redeclared_app_settings_in_app_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt"
        p.write_text(p.read_text() + "\ndata class AppSettings(val themeMode: Int = 0)\n")
        self.assert_problem("moved declaration still in app")


    def test_resurrected_screening_config_codec_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/data/ScreeningConfigCodec.kt"
        p.write_text("package org.evensteven.phone.data\n")
        self.assert_problem("moved file still in app")


if __name__ == "__main__":
    unittest.main(verbosity=2)
