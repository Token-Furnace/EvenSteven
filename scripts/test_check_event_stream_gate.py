import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from check_event_stream_gate import check, main, GATE_FILES


def make_root(tmp: Path) -> Path:
    root = tmp / "repo"
    for rel in GATE_FILES:
        p = root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text("package org.evensteven.phone.diagnostics\n", encoding="utf-8")
    return root


class CheckEventStreamGateTest(unittest.TestCase):

    def test_clean_tree_passes(self):
        with tempfile.TemporaryDirectory() as td:
            root = make_root(Path(td))
            self.assertEqual(check(root), [])

    def test_buildconfig_token_flagged(self):
        with tempfile.TemporaryDirectory() as td:
            root = make_root(Path(td))
            target = root / GATE_FILES[0]
            target.write_text("import org.evensteven.phone.BuildConfig\n", encoding="utf-8")
            findings = check(root)
            self.assertTrue(any("build-type-token" in f and "BuildConfig" in f for f in findings), findings)

    def test_debugbuild_identifier_flagged(self):
        with tempfile.TemporaryDirectory() as td:
            root = make_root(Path(td))
            target = root / GATE_FILES[2]
            target.write_text("val debugBuild = true\n", encoding="utf-8")
            findings = check(root)
            self.assertTrue(any("debugBuild" in f for f in findings), findings)

    def test_missing_gate_file_flagged(self):
        with tempfile.TemporaryDirectory() as td:
            root = make_root(Path(td))
            (root / GATE_FILES[4]).unlink()
            findings = check(root)
            self.assertTrue(any("missing" in f for f in findings), findings)

    def test_main_clean_exit_zero(self):
        with tempfile.TemporaryDirectory() as td:
            root = make_root(Path(td))
            rc = main(["--root", str(root)])
            self.assertEqual(rc, 0)

    def test_main_violation_exit_one(self):
        with tempfile.TemporaryDirectory() as td:
            root = make_root(Path(td))
            target = root / GATE_FILES[1]
            target.write_text("val x = BuildConfig.DEBUG\n", encoding="utf-8")
            rc = main(["--root", str(root)])
            self.assertEqual(rc, 1)


if __name__ == "__main__":
    unittest.main()
