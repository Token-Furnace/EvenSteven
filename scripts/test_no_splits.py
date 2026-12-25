"""Tests for check_no_splits.py (#1299 owner rule 25 Dec).

Hermetic: fixture trees are written under a tempdir and mutated in place; the
real tree is also checked read-only by test_real_tree_pass.
"""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
CHK = HERE / "check_no_splits.py"
sys.path.insert(0, str(HERE))
import check_no_splits as ns  # noqa: E402

ALL_ENTRIES = sorted(ns.ALLOWED) + sorted(ns.REMOVE_IN_1299) + sorted(ns.TEMPORARY)


def write(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


class NoSplitsGuard(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)
        self.make_baseline(self.root)

    # ------------------------------------------------------------------
    def make_baseline(self, root):
        root = Path(root)
        uses = "\n".join(
            f'val p{i} = providers.gradleProperty("{name}").orNull'
            for i, name in enumerate(ALL_ENTRIES)
        )
        write(root / "settings.gradle.kts", f"""
pluginManagement {{ repositories {{ google() }} }}
val remoteControlOn = providers.gradleProperty("remoteControl").isPresent
{uses}
if (!providers.gradleProperty("shellOnly").isPresent) {{
    include(":app")
}}
""")
        write(root / "app" / "build.gradle.kts", f"""
plugins {{ id("com.android.application") }}
android {{
    namespace = "t"
    flavorDimensions += "smsRoleScope"
    productFlavors {{
        create("smsRoleProof") {{ dimension = "smsRoleScope" }}
    }}
    buildTypes {{
        debug {{ }}
        release {{ }}
    }}
}}
val smsRoleProof = providers.gradleProperty("smsRoleProof").orNull == "true"
val smsProofShip = providers.gradleProperty("smsProofShip").orNull == "true"
if (smsRoleProof) {{
    flavorDimensions += "smsRoleScope"
}}
""")
        write(root / "gradle.properties", "org.gradle.jvmargs=-Xmx2g\nandroid.useAndroidX=true\n")
        write(root / ".github" / "workflows" / "ci.yml", """
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - run: gradle :app:assembleRelease -PabiSplits=true --no-daemon
""")
        write(root / "fdroid" / "org.evensteven.phone.yml", "Builds: []\n")

    def problems(self, root=None):
        root = root or self.root
        violations, _notes, _ev = ns.check_tree(root)
        return violations

    def assert_problem(self, needle, root=None):
        found = self.problems(root)
        self.assertTrue(found, "mutation must fail the guard")
        self.assertTrue(any(needle in p for p in found), found)

    def assert_clean(self, root=None):
        found = self.problems(root)
        self.assertFalse(found, f"baseline must pass, got {found}")

    # ------------------------------------------------------------------
    def test_baseline_passes(self):
        self.assert_clean()

    def test_real_tree_pass(self):
        rc = subprocess.run(
            [sys.executable, str(CHK), "."], cwd=str(ROOT),
            capture_output=True, text=True)
        self.assertEqual(rc.returncode, 0, rc.stdout + rc.stderr)
        self.assertIn("no-splits: PASS", rc.stdout)

    def test_bad_root_exit_2(self):
        rc = subprocess.run(
            [sys.executable, str(CHK), str(self.root / "nope")],
            capture_output=True, text=True)
        self.assertEqual(rc.returncode, 2)

    # ------------------------------------------------------------------
    def test_new_flavor_fails(self):
        p = self.root / "app" / "build.gradle.kts"
        p.write_text(p.read_text(encoding="utf-8") +
                     '\nandroid { productFlavors { create("newFlavor") { } } }\n',
                     encoding="utf-8")
        self.assert_problem("newFlavor")

    def test_new_flavor_dimension_fails(self):
        p = self.root / "app" / "build.gradle.kts"
        p.write_text(p.read_text() + '\nflavorDimensions += "newDim"\n', encoding="utf-8")
        self.assert_problem("newDim")

    def test_new_build_type_fails(self):
        p = self.root / "app" / "build.gradle.kts"
        p.write_text(p.read_text() + "\nandroid { buildTypes { newType { } } }\n", encoding="utf-8")
        self.assert_problem("newType")

    def test_new_build_type_getbyname_fails(self):
        p = self.root / "app" / "build.gradle.kts"
        p.write_text(p.read_text() + '\nandroid { buildTypes { getByName("newTypeB") { } } }\n',
                     encoding="utf-8")
        self.assert_problem("newTypeB")

    def test_new_gradle_property_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(p.read_text() + '\nval x = providers.gradleProperty("newProp").orNull\n',
                     encoding="utf-8")
        self.assert_problem("newProp")

    def test_new_property_only_in_workflow_fails(self):
        p = self.root / ".github" / "workflows" / "ci.yml"
        p.write_text(p.read_text() + "\n      - run: gradle help -PnewSwitch=true\n", encoding="utf-8")
        self.assert_problem("newSwitch")

    def test_new_gradle_properties_key_fails(self):
        p = self.root / "gradle.properties"
        p.write_text(p.read_text() + "\nnewKey=1\n", encoding="utf-8")
        self.assert_problem("newKey")

    def test_new_system_env_in_build_file_fails(self):
        p = self.root / "app" / "build.gradle.kts"
        p.write_text(p.read_text() + '\nval e = System.getenv("NEW_ENV_VAR")\n', encoding="utf-8")
        self.assert_problem("NEW_ENV_VAR")

    def test_toolchain_env_exempt(self):
        p = self.root / "app" / "build.gradle.kts"
        p.write_text(p.read_text() + '\nval e = System.getenv("ANDROID_NDK_HOME")\n',
                     encoding="utf-8")
        self.assert_clean()

    def test_unused_allowlist_entry_fails(self):
        # drop every occurrence of abiSplits from the fixture
        for rel in ("settings.gradle.kts", ".github/workflows/ci.yml"):
            p = self.root / rel
            text = p.read_text(encoding="utf-8")
            p.write_text(text.replace("abiSplits", "zzzRemoved"), encoding="utf-8")
        self.assert_problem("abiSplits")

    def test_unused_remote_control_entry_fails_when_absent(self):
        for p in self.root.rglob("*"):
            if p.is_file():
                t = p.read_text(encoding="utf-8", errors="replace")
                if "remoteControl" in t:
                    p.write_text(t.replace("remoteControl", "zzzRemoved"), encoding="utf-8")
        self.assert_problem("remoteControl")

    def test_remove_entry_present_passes_and_unused_fails(self):
        # googlePush is used in the baseline; removing its use without
        # removing the REMOVE_IN_1299 entry must fail (unused entry).
        p = self.root / "settings.gradle.kts"
        text = p.read_text(encoding="utf-8")
        self.assertIn("googlePush", text)
        p.write_text(text.replace('providers.gradleProperty("googlePush")',
                                  'providers.gradleProperty("zzzRemoved")'),
                     encoding="utf-8")
        wf = self.root / ".github" / "workflows" / "ci.yml"
        wf.write_text(wf.read_text(encoding="utf-8").replace("-PgooglePush", "-PzzzRemoved"),
                      encoding="utf-8")
        self.assert_problem("googlePush")

    def test_temporary_entry_unused_fails(self):
        p = self.root / "settings.gradle.kts"
        text = p.read_text(encoding="utf-8")
        p.write_text(text.replace('providers.gradleProperty("smsProofShip")',
                                  'providers.gradleProperty("zzzRemoved")'),
                     encoding="utf-8")
        q = self.root / "app" / "build.gradle.kts"
        text = q.read_text(encoding="utf-8")
        q.write_text(text.replace('providers.gradleProperty("smsProofShip")',
                                  'providers.gradleProperty("zzzRemoved")'),
                     encoding="utf-8")
        self.assert_problem("smsProofShip")


if __name__ == "__main__":
    unittest.main()
