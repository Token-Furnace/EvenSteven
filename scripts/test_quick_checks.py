import contextlib
import io
import sys
import tempfile
import unittest
from pathlib import Path

from scripts.run_quick_checks import CHECKS, QuickCheck, _script_test_modules, main, run_checks


def _expected_checks():
    py = sys.executable
    return (
        QuickCheck(
            "Test release and native alignment checks",
            (py, "-m", "unittest", "discover", "-s", "scripts", "-p", "test_*.py"),
        ),
        QuickCheck(
            "Generate UI catalog and check coverage (#489 slice A)",
            (py, "scripts/build_ui_catalog.py", "--root", "."),
            setup=True,
        ),
        QuickCheck(
            "Network-free conformance tests (#489 tests 2/3)",
            (py, "-m", "unittest", "-v"),
            cwd="scripts/conformance",
        ),
        QuickCheck(
            "Check cellular base dependency guard",
            (py, "scripts/check_dep_guard.py", "."),
        ),
        QuickCheck(
            "Check locale parity and RTL rules",
            (py, "scripts/check_locale_parity.py", "--root", ".", "--strict"),
        ),
        QuickCheck(
            "Check accessibility rules",
            (py, "scripts/check_a11y.py", "--root", "."),
        ),
        QuickCheck(
            "Check routing boundary",
            (py, "scripts/check_routing_boundary.py", "--root", "."),
        ),
        QuickCheck(
            "Check sip-api boundary",
            (py, "scripts/check_sip_api.py", "--root", "."),
        ),
        QuickCheck(
            "Check extracted #20 screens stay out of MainActivity",
            (py, "scripts/check_ui_screens.py", "--root", "."),
        ),
        QuickCheck(
            "Check :ui module boundary (#20)",
            (py, "scripts/check_ui_module.py", "--root", "."),
        ),
        QuickCheck(
            "Check engine-free build boundary (#25)",
            (py, "scripts/check_engine_free.py", "--root", "."),
        ),
        QuickCheck(
            "Check engine-linphone module boundary (#22)",
            (py, "scripts/check_engine_linphone.py", "--root", "."),
        ),
        QuickCheck(
            "Check testTags on interactive elements (#489 slice A)",
            (py, "scripts/check_testtags.py", "--root", "."),
        ),
        QuickCheck(
            "Check foreground service types",
            (py, "scripts/check_foreground_service_types.py", "--root", "."),
        ),
        QuickCheck(
            "Check push Android boundary (#19)",
            (py, "scripts/check_push_android.py", "."),
        ),
        QuickCheck(
            "Check SMS release gate",
            (py, "scripts/check_sms_release_gate.py", "--root", "."),
        ),
        QuickCheck(
            "Check event stream gate (#624 HOLD: runtime switch only)",
            (py, "scripts/check_event_stream_gate.py", "--root", "."),
        ),
        QuickCheck(
            "Check SIP TLS root bundle freshness (offline)",
            (py, "-I", "scripts/check_ca_bundle.py"),
        ),
    )


class QuickCheckListTest(unittest.TestCase):
    def test_pinned_list_matches_ci_quick_checks_exactly(self):
        self.assertEqual(CHECKS, _expected_checks())
        self.assertEqual(len(CHECKS), 18)

    def test_empty_list_is_loud_nonzero_not_green(self):
        out = io.StringIO()
        with tempfile.TemporaryDirectory() as root, contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            rc = run_checks(Path(root), ())
        self.assertEqual(rc, 2)
        self.assertIn("no checks configured", out.getvalue())

    def test_script_test_module_discovery_uses_scripts_top_level(self):
        root = Path(__file__).resolve().parent.parent
        modules = _script_test_modules(root)
        self.assertIn("scripts.test_quick_checks", modules)
        self.assertTrue(all(module.startswith("scripts.test_") for module in modules))
        self.assertEqual(len(modules), len(set(modules)))

    def test_missing_list_file_is_loud_nonzero_not_green(self):
        out = io.StringIO()
        with tempfile.TemporaryDirectory() as root, contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            rc = main(["--root", root])
        self.assertEqual(rc, 2)
        self.assertIn("does not carry the quick-check list", out.getvalue())


class QuickCheckSeededFaultTest(unittest.TestCase):
    """Seed one failing check for each measured-failure family.

    The fake commands are deliberate stubs in a temp root; they do not weaken
    or replace the pinned production commands tested above.
    """

    FAMILIES = (
        ("Python script tests", "test release and native alignment checks"),
        ("UI catalog", "generate ui catalog and check coverage (#489 slice a)"),
        ("testTags", "check testtags on interactive elements (#489 slice a)"),
        ("event stream gate", "check event stream gate (#624 hold: runtime switch only)"),
    )

    def _run_family(self, family: str) -> tuple[int, str]:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            script = root / "seeded_fail.py"
            script.write_text(
                "import sys\nprint('seeded fault: " + family + "')\nsys.exit(7)\n",
                encoding="utf-8",
            )
            checks = (
                QuickCheck(
                    f"seeded {family}",
                    (sys.executable, "seeded_fail.py"),
                ),
                QuickCheck("must not run after failure", (sys.executable, "-c", "raise SystemExit(99)")),
            )
            out = io.StringIO()
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
                rc = run_checks(root, checks)
            return rc, out.getvalue()

    def test_each_family_fails_loudly_and_stops(self):
        for family, _needle in self.FAMILIES:
            with self.subTest(family=family):
                rc, output = self._run_family(family)
                self.assertEqual(rc, 1)
                self.assertIn(f"seeded {family}", output)
                self.assertIn("FAIL rc=7", output)
                self.assertIn("repeat:", output)
                self.assertIn("[2/2] must not run after failure: FAIL rc=99", output)
                self.assertIn("seeded " + family + ", must not run after failure", output)

    def test_all_pass_returns_zero(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            checks = (QuickCheck("seeded ok", (sys.executable, "-c", "raise SystemExit(0)")),)
            out = io.StringIO()
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
                rc = run_checks(root, checks)
            self.assertEqual(rc, 0, out.getvalue())
            self.assertIn("quick-checks: PASS 1/1", out.getvalue())


if __name__ == "__main__":
    unittest.main()
