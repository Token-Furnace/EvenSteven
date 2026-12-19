"""Tests for check_ui_screens.py (#20 boundary guard).

Hermetic: tempfile copies of the real ui sources are mutated only inside
the copy; the real tree is also checked read-only.
"""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
CHK = HERE / "check_ui_screens.py"
sys.path.insert(0, str(HERE))
import check_ui_screens as guard  # noqa: E402

UI = "app/src/main/java/org/evensteven/phone/ui"


def copy_tree(dest):
    dest = Path(dest)
    for rel in (f"{UI}/MainActivity.kt", f"{UI}/RecentsTab.kt",
                f"{UI}/FavoritesTab.kt", f"{UI}/ContactsTab.kt"):
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / rel, target)
    return dest


class UiScreensBoundary(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = copy_tree(self._tmp.name)

    def assert_problem(self, needle):
        found = guard.problems(self.root)
        self.assertTrue(found, "mutation must fail the checker")
        self.assertTrue(any(needle in p for p in found), found)

    def test_real_tree_is_green(self):
        self.assertEqual(guard.problems(ROOT), [])

    def test_copied_tree_is_green(self):
        self.assertEqual(guard.problems(self.root), [])

    def test_cli_exit_zero_on_real_tree(self):
        r = subprocess.run(
            [sys.executable, "-B", str(CHK), "--root", str(ROOT)],
            capture_output=True, text=True,
        )
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("0 violation(s)", r.stdout)

    def test_resurrected_recents_tab_in_main_fails(self):
        p = self.root / f"{UI}/MainActivity.kt"
        p.write_text(p.read_text() + "\nprivate fun RecentsTab() {}\n")
        self.assert_problem("resurrected in MainActivity")

    def test_resurrected_load_device_contacts_in_main_fails(self):
        p = self.root / f"{UI}/MainActivity.kt"
        p.write_text(
            p.read_text()
            + '\ninternal fun loadDeviceContacts(context: android.content.Context): List<org.evensteven.phone.model.DeviceContact> = emptyList()\n'
        )
        self.assert_problem("resurrected in MainActivity")

    def test_missing_home_declaration_fails(self):
        p = self.root / f"{UI}/ContactsTab.kt"
        p.write_text(p.read_text().replace("fun ContactsTab(", "fun ContactsTabRemoved("))
        self.assert_problem("missing declaration")

    def test_missing_home_file_fails(self):
        (self.root / f"{UI}/FavoritesTab.kt").unlink()
        self.assert_problem("missing home file")


if __name__ == "__main__":
    unittest.main(verbosity=2)
