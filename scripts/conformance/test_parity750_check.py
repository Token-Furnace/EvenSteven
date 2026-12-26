#!/usr/bin/env python3
"""Tests for parity750_check.py, incl. the #752 relay-offline/relay-online cases.

Run from this folder:
    . ./env.sh && python3 -m unittest test_parity750_check -v

The original test_parity750_check.py was NOT attached to the task, so the
A1-A6 regression cases below were re-derived by running the pre-patch
checker on the two baseline captures (dead-selected checked as
offline-sip/sim-selected/online, online-typed checked as online/
offline-sip) and pinning those exact outcomes.

Relay mutants are synthetic captures built by mutating the baselines:
neither baseline qualifies as relay-required (every account has
useEmbeddedTailscale=False), so the relay-on/off states and the
reason/turn-on nodes are injected by the builders below. The builders are
also used to emit the mutant JSON files in ./mutants/ (see FINDINGS.md).
"""

import copy
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import parity750_check as checker  # noqa: E402

DEAD = HERE / "fixtures/seen750-dead-selected.json"
ONLINE = HERE / "fixtures/seen750-online-typed.json"


def load(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def dead_seen():
    return copy.deepcopy(load(DEAD))


def online_seen():
    return copy.deepcopy(load(ONLINE))


def _node(**overrides):
    """A wire-shaped node (same keys as the baseline captures)."""
    node = {
        "availableActions": [],
        "bounds": {"bottom": 2800, "left": 100, "right": 980, "top": 2700},
        "checked": None,
        "clickable": False,
        "contentDescription": None,
        "editable": False,
        "enabled": True,
        "focused": False,
        "kind": "node[0]",
        "nodeId": "node[0]",
        "ref": "node[0]",
        "role": "unknown",
        "selected": None,
        "stateDescription": None,
        "testTag": None,
        "text": None,
        "value": None,
        "children": [],
    }
    node.update(overrides)
    return node


def reason_node(content_description=None, text="Built-in Tailscale is offline"):
    return _node(
        kind="dialpad_relay_reason",
        ref="dialpad_relay_reason",
        testTag="dialpad_relay_reason",
        nodeId="dialpad_relay_reason",
        role="unknown",
        clickable=False,
        contentDescription=content_description,
        text=text,
    )


def turn_on_button(content_description="Turn on built-in Tailscale",
                   text=None, enabled=True, clickable=True, role="button",
                   ref="dialpad_turn_on_tailscale_button", children=None):
    return _node(
        kind=ref,
        ref=ref,
        testTag=ref,
        nodeId=ref,
        role=role,
        clickable=clickable,
        enabled=enabled,
        availableActions=["tap"] if clickable else [],
        contentDescription=content_description,
        text=text,
        children=children or [],
    )


def add_relay_nodes(seen, with_button=True, **button_kwargs):
    """Append the #752 reason node (+ optionally the turn-on button)."""
    seen["nodes"] = list(seen["nodes"]) + [reason_node(
        content_description=button_kwargs.pop("reason_cd", None))]
    if with_button:
        seen["nodes"].append(turn_on_button(**button_kwargs))
    return seen


def make_relay_pass_seen():
    """(i) Full PASS mutant for relay-offline, from dead-selected:
    dead (failed) account made relay-required, embedded still False,
    reason text node + turn-on button carrying the wording in its cd."""
    seen = dead_seen()
    seen["accounts"][0]["useEmbeddedTailscale"] = True
    # telemetry.pathProfile.embeddedTailscaleEnabled is already False and
    # registration is already 'failed' in this capture.
    return add_relay_nodes(seen)


def make_relay_online_seen(stale_button=False):
    """(iii) relay-online mutant: relay-required account, embedded True,
    registration registered. Optionally leave a stale turn-on button."""
    seen = dead_seen()
    seen["accounts"][0]["useEmbeddedTailscale"] = True
    seen["accounts"][0]["registration"] = "registered"
    seen["telemetry"]["pathProfile"]["embeddedTailscaleEnabled"] = True
    seen["telemetry"]["pathProfile"]["embeddedTailscaleState"] = "RUNNING"
    if stale_button:
        seen["nodes"] = list(seen["nodes"]) + [turn_on_button()]
    return seen


def status(report, name):
    return report["assertions"][name]["status"]


class BaselineRegressionTest(unittest.TestCase):
    """A1-A6 outcomes on the real captures, pinned from the pre-patch
    checker (see module docstring). Must not change with the relay patch.
    """

    def test_dead_offline_sip(self):
        r = checker.check(dead_seen(), "offline-sip")
        self.assertEqual(
            {k: v["status"] for k, v in r["assertions"].items()},
            {"A1": "PASS", "A2": "FAIL", "A3": "FAIL", "A4": "FAIL",
             "A5": "PASS", "A6": "NA"})
        self.assertEqual((r["overall"], r["exitCode"]), ("FAIL", 1))

    def test_dead_sim_selected(self):
        r = checker.check(dead_seen(), "sim-selected")
        self.assertEqual(
            {k: v["status"] for k, v in r["assertions"].items()},
            {"A1": "PASS", "A2": "FAIL", "A3": "FAIL", "A4": "FAIL",
             "A5": "PASS", "A6": "NA"})

    def test_dead_as_online(self):
        r = checker.check(dead_seen(), "online")
        self.assertEqual(status(r, "A1"), "PASS")
        self.assertEqual(status(r, "A5"), "PASS")
        self.assertEqual(status(r, "A6"), "FAIL")  # registration='failed'
        self.assertEqual(r["overall"], "FAIL")

    def test_online_typed_online(self):
        r = checker.check(online_seen(), "online")
        self.assertEqual(status(r, "A1"), "PASS")
        self.assertEqual(status(r, "A5"), "PASS")
        self.assertEqual(status(r, "A6"), "PASS")
        self.assertEqual((r["overall"], r["exitCode"]), ("PASS", 0))

    def test_online_typed_as_offline_sip(self):
        r = checker.check(online_seen(), "offline-sip")
        self.assertEqual(status(r, "A1"), "PASS")
        self.assertEqual(status(r, "A2"), "FAIL")  # registered + button on
        self.assertEqual(status(r, "A3"), "FAIL")
        self.assertEqual(status(r, "A4"), "FAIL")
        self.assertEqual(status(r, "A5"), "PASS")
        self.assertEqual(r["overall"], "FAIL")

    def test_old_cases_have_no_b_assertions_and_unchanged_shape(self):
        for seen, case in ((dead_seen(), "offline-sip"),
                           (online_seen(), "online")):
            r = checker.check(seen, case)
            self.assertEqual(set(r["assertions"]),
                             {"A1", "A2", "A3", "A4", "A5", "A6"})
            self.assertNotIn("relay", r)
            self.assertEqual(set(r["selectedAccount"]),
                             {"id", "label", "registration", "enabled"})


class RelayBaselineTest(unittest.TestCase):
    """Neither baseline is relay-required: every account carries
    useEmbeddedTailscale=False, embeddedTailscaleEnabled=False/STOPPED,
    and no node mentions Tailscale. So B0 fails on detection, and the
    node assertions fail for lack of any relay wording."""

    def test_dead_relay_offline(self):
        r = checker.check(dead_seen(), "relay-offline")
        self.assertEqual(status(r, "A1"), "PASS")   # selected resolves
        self.assertEqual(status(r, "A5"), "PASS")
        self.assertEqual(status(r, "B0"), "FAIL")
        self.assertEqual(status(r, "B1"), "FAIL")
        self.assertEqual(status(r, "B2"), "FAIL")
        self.assertEqual(status(r, "B3"), "FAIL")
        self.assertEqual((r["overall"], r["exitCode"]), ("FAIL", 1))
        ev = r["assertions"]["B0"]["evidence"]
        self.assertIn("useEmbeddedTailscale", ev)
        self.assertIn("no account has value true", ev)
        self.assertIn("available account keys", ev)
        self.assertIsNone(r["relay"]["candidateAccountId"])
        self.assertIs(r["relay"]["embeddedTailscaleEnabled"], False)
        self.assertEqual(r["relay"]["embeddedTailscaleState"], "STOPPED")

    def test_online_relay_offline_and_online(self):
        r = checker.check(online_seen(), "relay-offline")
        self.assertEqual(status(r, "B0"), "FAIL")
        self.assertEqual(status(r, "B1"), "FAIL")
        self.assertEqual(status(r, "B2"), "FAIL")
        self.assertEqual(status(r, "B3"), "FAIL")
        # Inverted B2 passes in isolation (no turn-on node anywhere),
        # but the case still fails on B0 (no relay candidate; embedded
        # is False, not True).
        r2 = checker.check(online_seen(), "relay-online")
        self.assertEqual(status(r2, "B0"), "FAIL")
        self.assertEqual(status(r2, "B2"), "PASS")
        self.assertEqual(r2["overall"], "FAIL")


class RelayOfflineMutantTest(unittest.TestCase):
    def test_full_pass_mutant(self):
        r = checker.check(make_relay_pass_seen(), "relay-offline")
        for name in ("A1", "A5", "B0", "B1", "B2", "B3"):
            self.assertEqual(status(r, name), "PASS", r["assertions"][name])
        self.assertEqual((r["overall"], r["exitCode"]), ("PASS", 0))
        self.assertIn("actionable-node", r["assertions"]["B3"]["evidence"])
        # The act step gets the button's identity from the report.
        action = r["relay"]["turnOnAction"]
        self.assertEqual(action["ref"], "dialpad_turn_on_tailscale_button")
        self.assertEqual(action["testTag"], "dialpad_turn_on_tailscale_button")
        self.assertEqual(action["matchedField"], "contentDescription")
        self.assertTrue(r["relay"]["candidateIsSelected"])
        self.assertEqual(r["relay"]["detectionRule"],
                         "explicit:useEmbeddedTailscale=true")
        self.assertIn("dialpad_turn_on_tailscale_button",
                      r["assertions"]["B2"]["evidence"])

    def test_missing_button_b2_fail(self):
        seen = dead_seen()
        seen["accounts"][0]["useEmbeddedTailscale"] = True
        add_relay_nodes(seen, with_button=False)
        r = checker.check(seen, "relay-offline")
        self.assertEqual(status(r, "B0"), "PASS")
        self.assertEqual(status(r, "B1"), "PASS")   # reason text remains
        self.assertEqual(status(r, "B2"), "FAIL")   # no one-tap fix
        self.assertEqual(status(r, "B3"), "FAIL")   # reason has no cd/sd
        self.assertEqual(r["overall"], "FAIL")
        self.assertIsNone(r["relay"]["turnOnAction"])

    def test_b3_via_reason_node_carrier(self):
        seen = dead_seen()
        seen["accounts"][0]["useEmbeddedTailscale"] = True
        add_relay_nodes(seen, content_description=None,
                        reason_cd="Built-in Tailscale is offline",
                        text="Turn on built-in Tailscale",
                        )
        # button text-only (no cd): B2 via text, B3 via the reason cd.
        r = checker.check(seen, "relay-offline")
        self.assertEqual(status(r, "B1"), "PASS")
        self.assertEqual(status(r, "B2"), "PASS")
        self.assertEqual(status(r, "B3"), "PASS")
        self.assertIn("reason-node", r["assertions"]["B3"]["evidence"])
        self.assertEqual(r["overall"], "PASS")

    def test_b3_fail_when_no_cd_carrier(self):
        seen = dead_seen()
        seen["accounts"][0]["useEmbeddedTailscale"] = True
        add_relay_nodes(seen, content_description=None,
                        text="Turn on built-in Tailscale")
        r = checker.check(seen, "relay-offline")
        self.assertEqual(status(r, "B1"), "PASS")
        self.assertEqual(status(r, "B2"), "PASS")
        self.assertEqual(status(r, "B3"), "FAIL")
        self.assertEqual(r["overall"], "FAIL")

    def test_non_actionable_turn_on_text_fails_b2(self):
        seen = dead_seen()
        seen["accounts"][0]["useEmbeddedTailscale"] = True
        add_relay_nodes(seen, clickable=False, role="unknown",
                        ref="dialpad_turn_on_tailscale_text",
                        text="Turn on built-in Tailscale",
                        content_description="Turn on built-in Tailscale")
        r = checker.check(seen, "relay-offline")
        self.assertEqual(status(r, "B1"), "PASS")
        self.assertEqual(status(r, "B2"), "FAIL")

    def test_disabled_button_fails_b2(self):
        seen = dead_seen()
        seen["accounts"][0]["useEmbeddedTailscale"] = True
        add_relay_nodes(seen, enabled=False)
        r = checker.check(seen, "relay-offline")
        self.assertEqual(status(r, "B2"), "FAIL")
        self.assertIn("disabled", r["assertions"]["B2"]["evidence"])
        self.assertIsNotNone(r["relay"]["disabledTurnOnAction"])

    def test_descendant_text_of_button_counts(self):
        seen = dead_seen()
        seen["accounts"][0]["useEmbeddedTailscale"] = True
        child = _node(kind="dialpad_turn_on_tailscale_button/node[0]",
                      ref="dialpad_turn_on_tailscale_button/node[0]",
                      nodeId="dialpad_turn_on_tailscale_button/node[0]",
                      text="Turn on built-in Tailscale")
        add_relay_nodes(seen, reason_cd="Built-in Tailscale is offline",
                        content_description=None, text=None, children=[child])
        r = checker.check(seen, "relay-offline")
        self.assertEqual(status(r, "B2"), "PASS")
        self.assertEqual(r["relay"]["turnOnAction"]["ref"],
                         "dialpad_turn_on_tailscale_button")
        self.assertIs(r["relay"]["turnOnAction"]["own"], False)
        self.assertEqual(r["overall"], "PASS")


class RelayDetectionTest(unittest.TestCase):
    def test_absent_fields_fallback_diagnostic(self):
        seen = dead_seen()
        del seen["accounts"][0]["useEmbeddedTailscale"]
        add_relay_nodes(seen)  # nodes fine; detection must still fail
        r = checker.check(seen, "relay-offline")
        self.assertEqual(status(r, "B0"), "FAIL")
        self.assertEqual(status(r, "B1"), "PASS")
        self.assertEqual(status(r, "B2"), "PASS")
        ev = r["assertions"]["B0"]["evidence"]
        self.assertIn("no relay-required candidate", ev)
        self.assertIn("available account keys", ev)
        for key in ("transport", "registration", "label"):
            self.assertIn(f"'{key}'", ev)
        self.assertIsNone(r["relay"]["detectionRule"])
        self.assertEqual(r["overall"], "FAIL")

    def test_hint_detection(self):
        seen = dead_seen()
        del seen["accounts"][0]["useEmbeddedTailscale"]
        seen["accounts"][0]["transport"] = "tailscale"
        add_relay_nodes(seen)
        r = checker.check(seen, "relay-offline")
        self.assertEqual(status(r, "B0"), "PASS")
        self.assertTrue(r["relay"]["detectionRule"].startswith("hint:transport"))
        self.assertEqual(r["overall"], "PASS")

    def test_explicit_false_vetoes_hint(self):
        seen = dead_seen()
        seen["accounts"][0]["transport"] = "tailscale"  # hint...
        # ...but useEmbeddedTailscale=False is explicit and authoritative.
        add_relay_nodes(seen)
        r = checker.check(seen, "relay-offline")
        self.assertEqual(status(r, "B0"), "FAIL")
        self.assertIsNone(r["relay"]["candidateAccountId"])

    def test_missing_embedded_flag_fails_b0(self):
        seen = make_relay_pass_seen()
        del seen["telemetry"]["pathProfile"]["embeddedTailscaleEnabled"]
        r = checker.check(seen, "relay-offline")
        self.assertEqual(status(r, "B0"), "FAIL")
        self.assertIn("pathProfile keys", r["assertions"]["B0"]["evidence"])
        self.assertEqual(r["overall"], "FAIL")


class RelayOnlineMutantTest(unittest.TestCase):
    def test_relay_online_pass(self):
        r = checker.check(make_relay_online_seen(), "relay-online")
        self.assertEqual(status(r, "B0"), "PASS")
        self.assertEqual(status(r, "B1"), "NA")
        self.assertEqual(status(r, "B2"), "PASS")  # no turn-on node
        self.assertEqual(status(r, "B3"), "NA")
        self.assertEqual((r["overall"], r["exitCode"]), ("PASS", 0))

    def test_relay_online_stale_button_fails(self):
        r = checker.check(make_relay_online_seen(stale_button=True),
                          "relay-online")
        self.assertEqual(status(r, "B0"), "PASS")
        self.assertEqual(status(r, "B2"), "FAIL")
        self.assertIn("dialpad_turn_on_tailscale_button",
                      r["assertions"]["B2"]["evidence"])
        self.assertEqual(r["relay"]["turnOnAction"]["testTag"],
                         "dialpad_turn_on_tailscale_button")
        self.assertEqual(r["overall"], "FAIL")

    def test_online_mutant_under_relay_offline_fails_b0(self):
        r = checker.check(make_relay_online_seen(), "relay-offline")
        self.assertEqual(status(r, "B0"), "FAIL")  # embedded on + registered


class CliTest(unittest.TestCase):
    def run_cli(self, *args):
        return subprocess.run(
            [sys.executable, str(HERE / "parity750_check.py"), *args],
            cwd=str(HERE), capture_output=True, text=True, timeout=60)

    def test_cli_baselines(self):
        p = self.run_cli(str(DEAD), "--case", "relay-offline")
        self.assertEqual(p.returncode, 1)
        self.assertIn("B1 FAIL", p.stdout)
        self.assertIn("B2 FAIL", p.stdout)
        p = self.run_cli(str(ONLINE), "--case", "online")
        self.assertEqual(p.returncode, 0)
        self.assertIn("OVERALL PASS", p.stdout)

    def test_cli_mutants_and_json(self):
        tmp_parent = HERE / "tmp" if (HERE / "tmp").exists() else None
        with tempfile.TemporaryDirectory(dir=str(tmp_parent) if tmp_parent else None) as td:
            pass_path = Path(td) / "relay-pass.json"
            pass_path.write_text(json.dumps(make_relay_pass_seen()),
                                 encoding="utf-8")
            p = self.run_cli(str(pass_path), "--case", "relay-offline", "--json")
            self.assertEqual(p.returncode, 0, p.stdout + p.stderr)
            report = json.loads(p.stdout)
            self.assertEqual(report["overall"], "PASS")
            self.assertEqual(report["relay"]["turnOnAction"]["testTag"],
                             "dialpad_turn_on_tailscale_button")

            stale_path = Path(td) / "relay-online-stale.json"
            stale_path.write_text(
                json.dumps(make_relay_online_seen(stale_button=True)),
                encoding="utf-8")
            p = self.run_cli(str(stale_path), "--case", "relay-online")
            self.assertEqual(p.returncode, 1)
            self.assertIn("B2 FAIL", p.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
