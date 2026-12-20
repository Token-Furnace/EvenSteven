#!/usr/bin/env python3
"""Unit tests for parity750_check.py (unittest, stdlib-only).

Covers:
  * baseline dead-selected capture  -> A1 PASS, A2 FAIL (enabled=true),
    A3 FAIL (no reason), A4 FAIL, A5 PASS, A6 n/a, exit 1
  * typed-online capture            -> A6 PASS, A2 n/a, exit 0
  * synthetic mutated copy          -> flip button enabled=false +
    inject reason node "Lab6013Dead is offline" (+contentDescription on
    button) -> all PASS, exit 0
  * malformed JSON                  -> exit 2
  * missing selectedLineId          -> A1 FAIL gracefully
"""

import copy
import json
import os
import subprocess
import sys
import unittest

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, BASE_DIR)

import parity750_check as pc  # noqa: E402


def load(name):
    with open(os.path.join(BASE_DIR, name), "r", encoding="utf-8") as f:
        return json.load(f)


class TestParity750Baseline(unittest.TestCase):
    """Real baseline capture: dead line selected, button enabled=true, no reason."""

    def test_baseline_dead_selected(self):
        seen = load("fixtures/seen750-dead-selected.json")
        report = pc.check(seen, "offline-sip")
        self.assertEqual(report["exitCode"], 1)
        self.assertEqual(report["overall"], "FAIL")
        a = report["assertions"]
        self.assertEqual(a["A1"]["status"], "PASS", a["A1"])
        self.assertEqual(a["A2"]["status"], "FAIL", a["A2"])
        self.assertIn("enabled=True", a["A2"]["evidence"])  # documented gap
        self.assertEqual(a["A3"]["status"], "FAIL", a["A3"])  # documented gap: no reason
        self.assertEqual(a["A4"]["status"], "FAIL", a["A4"])
        self.assertEqual(a["A5"]["status"], "PASS", a["A5"])
        self.assertEqual(a["A6"]["status"], "NA", a["A6"])

    def test_cli_baseline_exit1(self):
        res = subprocess.run(
            [sys.executable, os.path.join(BASE_DIR, "parity750_check.py"),
             os.path.join(BASE_DIR, "fixtures/seen750-dead-selected.json"), "--case", "offline-sip"],
            capture_output=True, text=True)
        self.assertEqual(res.returncode, 1)
        self.assertIn("A2 FAIL", res.stdout)
        self.assertIn("A3 FAIL", res.stdout)
        self.assertIn("OVERALL FAIL", res.stdout)

    def test_cli_baseline_json(self):
        res = subprocess.run(
            [sys.executable, os.path.join(BASE_DIR, "parity750_check.py"),
             os.path.join(BASE_DIR, "fixtures/seen750-dead-selected.json"), "--case",
             "offline-sip", "--json"],
            capture_output=True, text=True)
        self.assertEqual(res.returncode, 1)
        rep = json.loads(res.stdout)
        self.assertEqual(rep["exitCode"], 1)
        self.assertEqual(rep["assertions"]["A2"]["status"], "FAIL")
        self.assertEqual(rep["assertions"]["A3"]["status"], "FAIL")


class TestParity750TypedOnline(unittest.TestCase):
    """Online registered line, number typed, buttons enabled=true."""

    def test_typed_online(self):
        seen = load("fixtures/seen750-online-typed.json")
        report = pc.check(seen, "online")
        self.assertEqual(report["exitCode"], 0)
        self.assertEqual(report["overall"], "PASS")
        a = report["assertions"]
        self.assertEqual(a["A1"]["status"], "PASS", a["A1"])
        self.assertEqual(a["A2"]["status"], "NA", a["A2"])
        self.assertEqual(a["A3"]["status"], "NA", a["A3"])
        self.assertEqual(a["A4"]["status"], "NA", a["A4"])
        self.assertEqual(a["A5"]["status"], "PASS", a["A5"])
        self.assertEqual(a["A6"]["status"], "PASS", a["A6"])
        self.assertIn("value='600'", a["A6"]["evidence"])

    def test_cli_online_exit0(self):
        res = subprocess.run(
            [sys.executable, os.path.join(BASE_DIR, "parity750_check.py"),
             os.path.join(BASE_DIR, "fixtures/seen750-online-typed.json"), "--case", "online"],
            capture_output=True, text=True)
        self.assertEqual(res.returncode, 0)
        self.assertIn("A6 PASS", res.stdout)
        self.assertIn("OVERALL PASS", res.stdout)


class TestParity750SyntheticMutated(unittest.TestCase):
    """Synthetic mutated baseline: grey button + injected reason -> all PASS."""

    def test_synthetic_mutated_all_pass(self):
        seen = copy.deepcopy(load("fixtures/seen750-dead-selected.json"))
        # Flip the SIP audio call button to disabled (greyed).
        btn = pc.first_node_by_ref(seen["nodes"], "dialpad_sip_audio_button")
        self.assertIsNotNone(btn, "dialpad_sip_audio_button not found")
        btn["enabled"] = False
        btn["contentDescription"] = ("Call via SIP: Audio - Lab6013Dead "
                                     "is offline")
        # Inject one short inline reason line under the dialpad naming the line.
        seen["nodes"].append({
            "kind": "dialpad_reason_line",
            "ref": "dialpad_reason_line",
            "testTag": "dialpad_reason_line",
            "text": "Lab6013Dead is offline",
            "contentDescription": "Lab6013Dead is offline",
            "stateDescription": None,
            "enabled": True,
            "clickable": False,
            "editable": False,
            "focused": False,
            "children": [],
        })
        report = pc.check(seen, "offline-sip", selected_label="Lab6013Dead")
        self.assertEqual(report["exitCode"], 0)
        self.assertEqual(report["overall"], "PASS")
        for name in ("A1", "A2", "A3", "A4", "A5"):
            self.assertEqual(report["assertions"][name]["status"], "PASS",
                             f"{name}: {report['assertions'][name]}")
        self.assertNotIn("REASON_WORDING_ONLY", report.get("sub", {}))


class TestParity750EdgeCases(unittest.TestCase):
    def test_missing_selectedlineid_a1_fail_graceful(self):
        seen = copy.deepcopy(load("fixtures/seen750-dead-selected.json"))
        seen["telemetry"].pop("selectedLineId", None)
        report = pc.check(seen, "offline-sip")
        self.assertEqual(report["assertions"]["A1"]["status"], "FAIL")
        self.assertEqual(report["exitCode"], 1)
        self.assertEqual(report["overall"], "FAIL")

    def test_malformed_json_exit2(self):
        bad = os.path.join(BASE_DIR, "tmp", "bad_cli.json")
        os.makedirs(os.path.dirname(bad), exist_ok=True)
        with open(bad, "w", encoding="utf-8") as f:
            f.write("{ not valid json")
        res = subprocess.run(
            [sys.executable, os.path.join(BASE_DIR, "parity750_check.py"), bad,
             "--case", "offline-sip"],
            capture_output=True, text=True)
        self.assertEqual(res.returncode, 2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
