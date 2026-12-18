"""Offline tests for scripts/check_ca_bundle.py (no network)."""
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(os.path.dirname(HERE), "app", "src", "main", "assets", "ca")
SCRIPT = os.path.join(HERE, "check_ca_bundle.py")


def run(*args):
    return subprocess.run([sys.executable, "-I", SCRIPT, *args], capture_output=True, text=True)


class CheckCaBundleTest(unittest.TestCase):
    def test_repo_bundle_is_consistent(self):
        # Age is checked against the snapshot date itself so this test never rots;
        # the real freshness gate is the CI step without --now.
        info_date = open(os.path.join(ASSETS, "BUNDLE-INFO.json")).read().split('"mozilla_as_of": "')[1][:10]
        r = run("--now", info_date)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_stale_snapshot_fails(self):
        r = run("--now", "2099-01-01")
        self.assertEqual(r.returncode, 1)
        self.assertIn("days old", r.stdout)

    def test_tampered_bundle_fails(self):
        with tempfile.TemporaryDirectory() as d:
            for f in os.listdir(ASSETS):
                shutil.copy(os.path.join(ASSETS, f), d)
            with open(os.path.join(d, "supplement.pem"), "a") as fh:
                fh.write("# tampered\n")
            info_date = open(os.path.join(d, "BUNDLE-INFO.json")).read().split('"mozilla_as_of": "')[1][:10]
            r = run("--assets", d, "--now", info_date)
            self.assertEqual(r.returncode, 1)
            self.assertIn("sha256", r.stdout)


if __name__ == "__main__":
    unittest.main()
