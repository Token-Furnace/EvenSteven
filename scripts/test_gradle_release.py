"""Exercise the release CI command with a stand-in for Gradle (#1606)."""

import subprocess
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("gradle-release.sh")
WARNING = "WARNING: R8: An error occurred when parsing kotlin metadata"


class ReleaseBuildTest(unittest.TestCase):
    def build(self, body):
        return subprocess.run(
            ["bash", "-c", 'gradle() { ' + body + '; }; source "$1"', "test", str(SCRIPT)],
            capture_output=True, text=True,
        )

    def test_successful_gradle_with_metadata_warning_fails_after_full_log(self):
        for stream in ("1", "2"):
            with self.subTest(stream=stream):
                result = self.build(f'echo "{WARNING}" >&{stream}; echo "BUILD SUCCESSFUL"')
                self.assertEqual(result.returncode, 1)
                self.assertIn(WARNING + "\nBUILD SUCCESSFUL", result.stdout)
                self.assertIn("::error::", result.stdout)

    def test_unrelated_warning_is_visible_and_allowed(self):
        result = self.build('echo "WARNING: R8: Missing class" >&2')
        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stdout, "WARNING: R8: Missing class\n")

    def test_gradle_failure_propagates(self):
        self.assertEqual(self.build("return 42").returncode, 42)
