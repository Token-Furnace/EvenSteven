"""Tests for check_core_messaging.py (#18 slice).

Hermetic: tempfile copies of the real settings, Gradle files and sources
are mutated only inside the copy; the real tree is also checked read-only.
"""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
CHK = HERE / "check_core_messaging.py"
sys.path.insert(0, str(HERE))
import check_core_messaging as core  # noqa: E402

GATEWAY = "core-messaging/src/main/kotlin/org/evensteven/phone/messaging/VoipMessageGateway.kt"
REPOSITORY = "app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt"


def copy_tree(dest):
    dest = Path(dest)
    for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / rel, target)
    shutil.copytree(
        ROOT / "core-messaging", dest / "core-messaging",
        ignore=shutil.ignore_patterns("build"),
    )
    shutil.copytree(
        ROOT / "app/src/main/java/org/evensteven/phone/messaging",
        dest / "app/src/main/java/org/evensteven/phone/messaging",
    )
    return dest


class CoreMessagingBoundary(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = copy_tree(self._tmp.name)

    def assert_problem(self, needle):
        found = core.problems(self.root)
        self.assertTrue(found, "mutation must fail the checker")
        self.assertTrue(any(needle in p for p in found), found)

    def append(self, rel, text):
        p = self.root / rel
        p.write_text(p.read_text() + text)

    def test_real_tree_is_green(self):
        self.assertEqual(core.problems(ROOT), [])

    def test_copied_tree_is_green(self):
        self.assertEqual(core.problems(self.root), [])

    def test_cli_exit_zero_on_real_tree(self):
        r = subprocess.run(
            [sys.executable, "-B", str(CHK), str(ROOT)],
            capture_output=True, text=True,
        )
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("0 violation(s)", r.stdout)

    def test_android_import_fails(self):
        self.append(GATEWAY, "\nimport android.content.Context\n")
        self.assert_problem("forbidden import")

    def test_engine_import_fails(self):
        self.append(GATEWAY, "\nimport org.linphone.core.Core\n")
        self.assert_problem("forbidden import")

    def test_app_layer_import_fails(self):
        self.append(GATEWAY, "\nimport org.evensteven.phone.sip.SipEngine\n")
        self.assert_problem("forbidden import")

    def test_forbidden_project_dependency_fails(self):
        self.append(
            "core-messaging/build.gradle.kts",
            '\ndependencies {\n    implementation(project(":feature-api"))\n}\n',
        )
        self.assert_problem("project(")

    def test_android_library_plugin_fails(self):
        p = self.root / "core-messaging/build.gradle.kts"
        p.write_text(p.read_text().replace("`java-library`", "`com.android.library`"))
        self.assert_problem("build shape")

    def test_missing_app_dependency_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace('implementation(project(":core-messaging"))', "")
        )
        self.assert_problem("app dependency")

    def test_missing_settings_include_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(p.read_text().replace('include(":core-messaging")\n', ""))
        self.assert_problem(":core-messaging")

    def test_resurrected_moved_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/messaging/VoipMessageGateway.kt"
        p.write_text("package org.evensteven.phone.messaging\n")
        self.assert_problem("moved file still in app")

    def test_storage_pin_fails(self):
        p = self.root / REPOSITORY
        p.write_text(p.read_text().replace("DB_VERSION = 1", "DB_VERSION = 2"))
        self.assert_problem("storage pin")

    def test_missing_store_contract_fails(self):
        p = self.root / "core-messaging/src/main/kotlin/org/evensteven/phone/messaging/VoipMessageStore.kt"
        p.write_text(p.read_text().replace("interface VoipMessageStore", "interface RenamedStore"))
        self.assert_problem("missing declaration")

    def test_adapter_must_implement_contract_fails(self):
        p = self.root / REPOSITORY
        p.write_text(p.read_text().replace(": VoipMessageStore", ""))
        self.assert_problem("implement VoipMessageStore")

    def test_comment_preserved_contract_removal_fails(self):
        p = self.root / REPOSITORY
        p.write_text(p.read_text().replace(": VoipMessageStore", "/* : VoipMessageStore */"))
        self.assertTrue(": VoipMessageStore" in p.read_text(), "mutation must keep the pin in a comment")
        self.assert_problem("implement VoipMessageStore")

    def test_version_pin_comment_evasion_fails(self):
        p = self.root / REPOSITORY
        p.write_text(p.read_text().replace("DB_VERSION = 1", "DB_VERSION = 2 // DB_VERSION = 1"))
        self.assertTrue("DB_VERSION = 1" in p.read_text(), "mutation must keep the pin in a comment")
        self.assert_problem("storage pin")

    def test_index_creation_removal_fails(self):
        p = self.root / REPOSITORY
        p.write_text(
            p.read_text().replace(
                'db.execSQL("CREATE INDEX idx_voip_msg_thread_ts ON $TABLE_MESSAGES(thread_key, timestamp_ms)")\n',
                "",
            )
        )
        self.assert_problem("schema pin")

    def test_table_const_comment_evasion_fails(self):
        p = self.root / REPOSITORY
        p.write_text(
            p.read_text().replace(
                'private const val TABLE_MESSAGES = "voip_messages"',
                'private const val TABLE_MESSAGES = "other" // TABLE_MESSAGES = "voip_messages"',
            )
        )
        self.assertTrue('TABLE_MESSAGES = "voip_messages"' in p.read_text(), "mutation must keep the pin in a comment")
        self.assert_problem("schema pin")


if __name__ == "__main__":
    unittest.main()
