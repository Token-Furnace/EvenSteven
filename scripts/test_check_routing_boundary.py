"""Tests for check_routing_boundary.py (#14 routing boundary slice).

Hermetic: every case builds a fresh synthetic mini-tree in a tempfile
directory; the real tree is never read or mutated. Mutation cases must
genuinely fail `scan`, so adding a forbidden import to a fixture tree fails
the suite.
"""

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROUTING = "app/src/main/java/org/evensteven/phone/routing"
CORE_ROUTING = "core-routing/src/main/kotlin/org/evensteven/phone/routing"
sys.path.insert(0, str(HERE))
import check_routing_boundary as routing  # noqa: E402


def write_tree(root, files):
    """Create {relative path: text} under root."""
    root = Path(root)
    for rel, text in files.items():
        p = root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(text, encoding="utf-8")
    return root


def clean_files():
    return {
        f"{ROUTING}/CallRouter.kt": (
            "package org.evensteven.phone.routing\n"
            "\n"
            "import org.evensteven.phone.model.CallLineId\n"
            "import org.evensteven.phone.model.RegistrationState\n"
            "import org.evensteven.phone.routing.SipTarget\n"
            "\n"
            "fun interface EmergencyNumberDetector {\n"
            "    fun isEmergencyNumber(normalizedNumber: String): Boolean\n"
            "}\n"
            "\n"
            "object CallRouter {\n"
            "    fun normalize(input: String): String = input.trim()\n"
            "}\n"
        ),
        f"{ROUTING}/SipTarget.kt": (
            "package org.evensteven.phone.routing\n"
            "\n"
            "object SipTarget {\n"
            "    fun looksLikeSip(input: String): Boolean = input.contains('@')\n"
            "}\n"
        ),
    }


class RoutingBoundary(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = write_tree(self._tmp.name, clean_files())

    def scan(self):
        return routing.scan(self.root)

    def assert_finding(self, needle):
        findings, checked, error = self.scan()
        self.assertIsNone(error)
        self.assertTrue(checked > 0)
        self.assertTrue(findings, "mutation must fail the checker")
        messages = [f"{f['path']}:{f['line']}: {f['rule']}: {f['message']}" for f in findings]
        self.assertTrue(any(needle in m for m in messages), messages)

    def assert_clean(self):
        findings, checked, error = self.scan()
        self.assertIsNone(error)
        self.assertEqual(findings, [])
        self.assertTrue(checked > 0)

    def append(self, rel, text):
        p = self.root / rel
        p.write_text(p.read_text(encoding="utf-8") + text, encoding="utf-8")

    # ------------------------------------------------------------------
    # Pass cases
    # ------------------------------------------------------------------

    def test_clean_tree_passes(self):
        self.assert_clean()

    def test_model_import_passes(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport org.evensteven.phone.model.AvailableLinesSnapshot\n")
        self.assert_clean()

    def test_model_wildcard_passes(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport org.evensteven.phone.model.*\n")
        self.assert_clean()

    def test_routing_import_passes(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport org.evensteven.phone.routing.RouteDecision\n")
        self.assert_clean()

    def test_kotlin_stdlib_passes(self):
        self.append(f"{ROUTING}/SipTarget.kt", "\nimport kotlin.math.max\nimport kotlinx.coroutines.flow.Flow\n")
        self.assert_clean()

    def test_similar_but_allowed_prefix_passes(self):
        # Must not match android.* or org.evensteven.phone.sip.* by accident.
        self.append(
            f"{ROUTING}/SipTarget.kt",
            "\nimport androidish.Thing\nimport org.evensteven.phone.siphon.Fake\n",
        )
        self.assert_clean()

    def test_commented_import_is_ignored(self):
        self.append(f"{ROUTING}/SipTarget.kt", "\n// import android.telecom.TelecomManager\n")
        self.assert_clean()

    # ------------------------------------------------------------------
    # Fail cases: one per forbidden-prefix family
    # ------------------------------------------------------------------

    def test_android_telecom_import_fails(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport android.telecom.TelecomManager\n")
        findings, _checked, _error = self.scan()
        self.assertEqual(len(findings), 1)
        self.assertEqual(findings[0]["rule"], "routing-boundary-import")
        self.assertEqual(findings[0]["path"], f"{ROUTING}/CallRouter.kt")
        self.assertEqual(findings[0]["import"], "android.telecom.TelecomManager")
        self.assert_finding("android.")

    def test_androidx_import_fails(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport androidx.compose.runtime.Immutable\n")
        self.assert_finding("androidx.")

    def test_linphone_import_fails(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport org.linphone.core.Core\n")
        self.assert_finding("org.linphone.")

    def test_sip_engine_import_fails(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport org.evensteven.phone.sip.SipEngine\n")
        findings, _checked, _error = self.scan()
        self.assertEqual(len(findings), 1)
        self.assertEqual(findings[0]["import"], "org.evensteven.phone.sip.SipEngine")
        self.assert_finding("org.evensteven.phone.sip.")

    def test_telecom_import_fails(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport org.evensteven.phone.telecom.CallManager\n")
        self.assert_finding("org.evensteven.phone.telecom.")

    def test_ui_import_fails(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport org.evensteven.phone.ui.DialpadSheet\n")
        self.assert_finding("org.evensteven.phone.ui.")

    def test_service_import_fails(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport org.evensteven.phone.service.CallService\n")
        self.assert_finding("org.evensteven.phone.service.")

    def test_wildcard_import_fails(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport android.telecom.*\n")
        self.assert_finding("android.")

    def test_alias_import_fails(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport android.os.Build as AndroidBuild\n")
        self.assert_finding("android.")

    def test_indented_import_fails(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\n    import android.content.Context\n")
        self.assert_finding("android.")

    def test_nested_file_import_fails(self):
        rel = f"{ROUTING}/internal/SipTargetSupport.kt"
        (self.root / rel).parent.mkdir(parents=True)
        (self.root / rel).write_text(
            "package org.evensteven.phone.routing.internal\n\nimport org.linphone.core.ProxyConfig\n",
            encoding="utf-8",
        )
        self.assert_finding("org.linphone.")

    def test_non_kt_file_is_ignored(self):
        (self.root / ROUTING / "README.md").write_text("import android.telecom.TelecomManager\n")
        self.assert_clean()

    # ------------------------------------------------------------------
    # Cannot check: exit code 2
    # ------------------------------------------------------------------

    def test_missing_routing_dir_is_error(self):
        empty = Path(self._tmp.name) / "empty"
        empty.mkdir()
        findings, checked, error = routing.scan(empty)
        self.assertEqual(findings, [])
        self.assertEqual(checked, 0)
        self.assertIn("missing routing sources", error)

    # ------------------------------------------------------------------
    # CLI contract
    # ------------------------------------------------------------------

    def cli(self, *args):
        return subprocess.run(
            [sys.executable, "-B", str(HERE / "check_routing_boundary.py"), *args],
            capture_output=True,
            text=True,
        )

    def test_cli_exit_zero_and_finding_format(self):
        r = self.cli(str(self.root))
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("0 violation(s)", r.stdout)

    def test_cli_exit_one_and_path_line_rule_format(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport android.telecom.TelecomManager\n")
        r = self.cli(str(self.root))
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        expected = f"{ROUTING}/CallRouter.kt:"
        self.assertIn(expected, r.stdout)
        self.assertRegex(
            r.stdout,
            rf"{ROUTING}/CallRouter\.kt:\d+: routing-boundary-import: ",
        )

    def test_cli_root_option_matches_positional(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport android.os.Build\n")
        positional = self.cli(str(self.root))
        option = self.cli("--root", str(self.root))
        self.assertEqual(positional.returncode, 1)
        self.assertEqual(option.returncode, 1)
        self.assertEqual(positional.stdout, option.stdout)

    def test_cli_exit_two_when_missing(self):
        empty = Path(self._tmp.name) / "empty"
        empty.mkdir()
        r = self.cli(str(empty))
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)

    def test_cli_json_shape_pass(self):
        r = self.cli(str(self.root), "--json")
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        payload = json.loads(r.stdout)
        self.assertTrue(payload["ok"])
        self.assertEqual(payload["rule"], "routing-boundary-import")
        self.assertEqual(payload["violations"], 0)
        self.assertEqual(payload["findings"], [])
        self.assertTrue(payload["checked"] > 0)

    def test_cli_json_shape_fail(self):
        self.append(f"{ROUTING}/CallRouter.kt", "\nimport org.evensteven.phone.sip.SipEngine\n")
        r = self.cli(str(self.root), "--json")
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        payload = json.loads(r.stdout)
        self.assertFalse(payload["ok"])
        self.assertEqual(payload["violations"], 1)
        finding = payload["findings"][0]
        self.assertEqual(finding["rule"], "routing-boundary-import")
        self.assertEqual(finding["import"], "org.evensteven.phone.sip.SipEngine")
        self.assertIsInstance(finding["line"], int)

    def test_cli_json_shape_missing(self):
        empty = Path(self._tmp.name) / "empty"
        empty.mkdir()
        r = self.cli(str(empty), "--json")
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)
        payload = json.loads(r.stdout)
        self.assertFalse(payload["ok"])
        self.assertIn("error", payload)

    def test_core_routing_file_is_scanned(self):
        # #14 slice: pure routing now lives in :core-routing; a forbidden
        # import there must fail the boundary checker just as in app/.
        rel = f"{CORE_ROUTING}/SimHandleIdentity.kt"
        write_tree(self.root, {
            rel: (
                "package org.evensteven.phone.routing\n"
                "\n"
                "import org.evensteven.phone.model.CallLineId\n"
            ),
        })
        self.assert_clean()
        self.append(rel, "\nimport android.telecom.TelecomManager\n")
        findings, _checked, _error = self.scan()
        self.assertEqual(len(findings), 1)
        self.assertEqual(findings[0]["path"], rel)
        self.assertEqual(findings[0]["import"], "android.telecom.TelecomManager")
        self.assert_finding("android.telecom.TelecomManager")

    def test_exempt_detector_file_passes_others_still_fail(self):
        write_tree(self.root, {
            f"{ROUTING}/AndroidEmergencyDetector.kt": (
                "package org.evensteven.phone.routing\n"
                "import android.content.Context\n"
            ),
        })
        self.assert_clean()
        self.append(f"{ROUTING}/CallRouter.kt", "import android.os.Build\n")
        self.assert_finding("android.os.Build")


if __name__ == "__main__":
    unittest.main(verbosity=2)
