"""The fork rehearsal receives the complete, enabled source recipe."""

import os
import re
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
from update_fdroid_rehearsal import prepare


class RehearsalRecipe(unittest.TestCase):
    def identity(self, source):
        text = source.read_text()
        return tuple(re.search(rf"(?m)^ +(?:- )?{field}: (.+)$", text).group(1)
                     for field in ("commit", "versionName", "versionCode"))

    def test_complete_recipe_matches_enabled_source(self):
        source = ROOT / "fdroid/org.evensteven.phone.yml"
        with tempfile.TemporaryDirectory() as tmp:
            result = Path(tmp) / "org.evensteven.phone.yml"
            prepare(source, result, *self.identity(source))
            self.assertEqual(result.read_text(), re.sub(
                r"(?m)^    disable:.*\n", "", source.read_text()))

    def test_changes_only_build_identity_and_disable(self):
        source = ROOT / "fdroid/org.evensteven.phone.yml"
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp) / "out.yml"
            prepare(source, output, "a" * 40, "1.2.0", "16")
            actual = output.read_text()
            original = source.read_text()
            self.assertIn("    commit: " + "a" * 40, actual)
            self.assertIn("  - versionName: 1.2.0\n    versionCode: 16", actual)
            self.assertNotIn("    disable:", actual)
            self.assertIn("echo fdroidSourceBuiltLinphone=true", actual)
            self.assertIn("-DENABLE_G729=ON", actual)
            old_commit, old_name, old_code = self.identity(source)
            self.assertEqual(actual.replace("    commit: " + "a" * 40, "    commit: " + old_commit)
                             .replace("  - versionName: 1.2.0\n    versionCode: 16",
                                      f"  - versionName: {old_name}\n    versionCode: {old_code}"),
                             re.sub(r"(?m)^    disable:.*\n", "", original))

    def test_rejects_missing_disable_before_write(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "source.yml"
            output = Path(tmp) / "out.yml"
            source.write_text(re.sub(r"(?m)^    disable:.*\n", "",
                                     (ROOT / "fdroid/org.evensteven.phone.yml").read_text()))
            with self.assertRaisesRegex(ValueError, "disable marker"):
                prepare(source, output, "a" * 40, "1.2.0", "16")
            self.assertFalse(output.exists())

    def test_workflow_ref_guard_rejects_outside_heads(self):
        workflow = (ROOT / ".github/workflows/fdroid-rehearsal.yml").read_text()
        start = workflow.index("      - name: Accept only same-repository branch refs")
        run = workflow.index("        run: |\n", start) + len("        run: |\n")
        end = workflow.index("      - name:", run)
        script = textwrap.dedent(workflow[run:end])
        for ref, allowed in (
            ("refs/heads/release/1.2.0", True),
            ("refs/heads/fix/6-fdroid-alpha1", True),
            ("refs/pull/1630/head", False),
            ("a" * 40, False),
            ("https://example.org/fork", False),
            ("refs/heads/../outside", False),
        ):
            result = subprocess.run(["bash", "-c", script],
                                    env={"SOURCE_REF": ref, "PATH": os.environ["PATH"]},
                                    capture_output=True, text=True)
            self.assertEqual(result.returncode == 0, allowed, (ref, result.stderr))
        self.assertLess(workflow.index("Accept only same-repository branch refs"),
                        workflow.index("Check out the candidate source"))
        self.assertLess(workflow.index("Prepare the complete recipe before loading the deploy key"),
                        workflow.index("Configure pinned GitLab SSH access"))
        self.assertLess(workflow.index("scripts/update_fdroid_rehearsal.py"),
                        workflow.index("Configure pinned GitLab SSH access"))


if __name__ == "__main__":
    unittest.main()
