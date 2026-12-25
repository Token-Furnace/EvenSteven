#!/usr/bin/env python3
"""unittest suite for scripts/es_run.py Step-0 client runner (scripts-only P0).

Run: python3 -m unittest scripts.test_es_run   (plain Python; hermetic: injectable
probe/fake port, no real 8477 connect in unit tests; --demo-fake offline-only labelled)
Adapted from the lane step0p0 prototype suite (52 tests) to the Option-A transport:
default refuses without door via es-remote ping/status exit-code probe; FakeTransport
only behind --demo-fake; allowlist/echo/guard tests unchanged in intent.
"""
import importlib.machinery
import importlib.util
import io
import json
import os
import re
import shutil
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import es_run  # noqa: E402


def write_script(dirpath, name, text):
    path = os.path.join(dirpath, name)
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(text)
    return path


def seen_tree(**over):
    """A #507-shaped seenTree door answer (docs/remote-api/api-schema.json shapes)."""
    base = {
        "v": 1, "revision": "cap-1234", "screen": "main", "tab": None,
        "dialogStack": [],
        "nodes": [
            {"ref": "main_status", "role": "Text", "kind": "status",
             "text": "Connected", "enabled": True, "checked": None},
            {"ref": "dialpad_number_textfield", "role": "TextField", "kind": "field",
             "text": "", "value": "5550100", "enabled": True},
        ],
        "call": {"state": "active", "direction": "outgoing", "remoteNumber": "+15550100",
                 "remoteName": "Alice Smith", "isVideo": False, "muted": False,
                 "speaker": False, "held": False, "durationSec": 12},
        "accounts": [{"id": "sip-test", "label": "Test Line", "engine": "linphone",
                      "registration": "registered", "lastRegisterError": None}],
        "notifications": [{"id": "n1", "kind": "sms", "text": "hello secret msg",
                           "actions": []}],
        "session": {"active": True, "controllerLabel": "ADB (loopback)",
                    "transport": "loopback", "idleTimeoutSec": 300},
        "telemetry": {"media": {"rtp": {"bytesSent": 1200, "bytesReceived": 900,
                                        "packetsLost": 1, "jitterMs": 3, "rttMs": 40},
                                 "codec": "opus"}},
    }
    base.update(over)
    return base


def audit_event(seq=1, action="action.tap", outcome="ACCEPTED", **over):
    ev = {"sequenceId": seq, "timestampMs": 1700000000000 + seq,
          "requestId": "req-%d" % seq, "keyId": "k%d" % seq,
          "transport": "ADB_LOOPBACK", "action": action,
          "outcome": outcome, "durationMs": 5}
    ev.update(over)
    return ev


class RunnerCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="esrun-test-")
        self.addCleanup(shutil.rmtree, self.tmp, True)

    def run_cli(self, script_text, name="t.es", result_dir=None, timeline=None):
        path = write_script(self.tmp, name, script_text)
        rdir = result_dir or os.path.join(self.tmp, "out")
        clock = es_run.FakeClock()
        transport = es_run.FakeTransport(timeline or es_run.DEFAULT_SCENARIO, clock)
        code = es_run.main(["run", path, "--result-dir", rdir], transport=transport,
                           clock=clock)
        with open(os.path.join(rdir, "result.json"), encoding="utf-8") as fh:
            res = json.load(fh)
        with open(os.path.join(rdir, "result.txt"), encoding="utf-8") as fh:
            txt = fh.read()
        return code, res, txt, rdir


class TestPassing(RunnerCase):
    def test_pass_exit0_and_result_fields(self):
        code, res, txt, _ = self.run_cli(
            "act action.tap op=tap ref=call_btn\nexpect line.status==connected within 5\n"
            "assert call.state==active for 2\nnote ok\n")
        self.assertEqual(code, 0)
        self.assertEqual(res["verdict"], "pass")
        self.assertEqual(res["schema"], "evensteven.result.v1")
        self.assertIn("python3 es_run.py run", res["repro"])
        self.assertIn("repro", txt.splitlines()[1])
        self.assertTrue(txt.splitlines()[0].startswith("pass"))
        self.assertLess(len(txt.splitlines()), 40)
        self.assertIn("firstDeviation", res)
        self.assertIsInstance(res["eventsBefore"], list)
        self.assertIsInstance(res["stateBefore"], dict)
        self.assertIsInstance(res["stateAfter"], dict)
        self.assertIn("repro", res)


class TestFailingExpect(RunnerCase):
    def test_fail_expect_first_deviation_and_prior_events(self):
        timeline = [
            {"at": 0.0, "snapshot": seen_tree(call={"state": "idle"}),
             "events": [audit_event(1), audit_event(2)]},
            {"at": 1.0, "snapshot": seen_tree(call={"state": "active"}),
             "events": [audit_event(3)]},
        ]
        code, res, txt, _ = self.run_cli(
            "act action.tap op=tap ref=b\nexpect door.never==yes within 2\n", timeline=timeline)
        self.assertEqual(code, 1)
        self.assertEqual(res["verdict"], "timeout")
        fd = res["firstDeviation"]
        self.assertIsNotNone(fd)
        for field in ("step", "condition", "expected", "actual", "at"):
            self.assertIn(field, fd)
        self.assertLessEqual(len(res["eventsBefore"]), 20)
        self.assertIsInstance(res["stateBefore"], dict)
        self.assertIsInstance(res["stateAfter"], dict)
        self.assertLess(len(txt.splitlines()), 40)
        self.assertTrue(txt.splitlines()[0].startswith("timeout"))

    def test_timeout_virtual_clock_no_real_waiting(self):
        t0 = time.monotonic()
        code, res, _, _ = self.run_cli(
            "expect never.true==1 within 30\n", timeline=[
                {"at": 0.0, "snapshot": {"never.true": "no"}, "events": []}])
        elapsed = time.monotonic() - t0
        self.assertEqual(code, 1)
        self.assertEqual(res["verdict"], "timeout")
        self.assertLess(elapsed, 5.0)


class TestAssertFor(RunnerCase):
    def test_assert_for_duration_pass(self):
        code, res, _, _ = self.run_cli(
            "act action.tap op=tap ref=x\nexpect line.status==connected within 5\nassert call.state==active for 2\n")
        self.assertEqual(code, 0)
        self.assertEqual(res["verdict"], "pass")

    def test_assert_false_at_poll_fails_with_first_deviation(self):
        code, res, txt, _ = self.run_cli(
            "act action.tap op=tap ref=x\nexpect line.status==connected within 5\nassert sound.sent==loud for 2\n")
        self.assertEqual(code, 1)
        self.assertEqual(res["verdict"], "fail")
        fd = res["firstDeviation"]
        self.assertIsNotNone(fd)
        self.assertIn("condition", fd)
        self.assertIn("actual", fd)
        self.assertTrue(txt.splitlines()[0].startswith("fail"))

    def test_assert_holds_whole_duration_detects_late_false(self):
        timeline = [
            {"at": 0.0, "snapshot": {"flag": "on"}, "events": []},
            {"at": 1.5, "snapshot": {"flag": "off"}, "events": []},
        ]
        code, res, _, _ = self.run_cli(
            "act action.tap op=tap ref=s1\nact action.tap op=tap ref=s2\nassert flag==on for 5\n", timeline=timeline)
        self.assertEqual(code, 1)
        self.assertEqual(res["verdict"], "fail")


class TestScrubbing(RunnerCase):
    SECRET_STATE = {
        "password": "hunter2secret",
        "user_token": "tok12345abc",
        "message_text": "hello secret msg",
        "peerLabel": "Alice Smith",
        "phone": "+1 (555) 123-4567",
        "fullNumber": "+441234567890",
        "keyId": "pub-abc-123",
        "line.status": "connected",
        "bytes.sent": 42,
    }
    SECRET_EVENT = audit_event(
        seq=7, action="action.text",
        body="plantedtokenXYZ plantedmsg", text="plantedmsg2",
        peerLabel="Bob Jones", contactName="Carol", callerId="+1 (555) 987-6543",
        kind="sms.inject")

    def timeline(self):
        st = seen_tree()
        st.update(self.SECRET_STATE)
        return [{"at": 0.0, "snapshot": dict(st), "events": [dict(self.SECRET_EVENT)]},
                {"at": 1.0, "snapshot": dict(st), "events": [dict(self.SECRET_EVENT)]}]

    def test_scrub_removes_secrets_from_result_json_and_txt(self):
        code, res, txt, rdir = self.run_cli(
            "act action.text op=text_input ref=f value=token=plantedtok99\n"
            "expect line.status==connected within 5\nassert door.never==x for 1\n",
            timeline=self.timeline())
        self.assertEqual(code, 1)
        blob = json.dumps(res) + "\n" + txt
        for secret in ("hunter2secret", "tok12345abc", "hello secret msg",
                       "Alice Smith", "+1 (555) 123-4567", "plantedtokenXYZ",
                       "plantedmsg", "Bob Jones", "Carol", "+1 (555) 987-6543",
                       "plantedtok99", "+441234567890"):
            self.assertNotIn(secret, blob, secret)
        self.assertIn("action.text", blob)
        evs = res["eventsBefore"]
        self.assertTrue(evs)
        for ev in evs:
            self.assertNotIn("plantedmsg", json.dumps(ev))

    def test_allowlist_drops_innocent_key_secret_and_keyname_secret(self):
        st = seen_tree()
        st["status"] = "hunter2"
        st["hunter2_key"] = "x"
        st["call"]["state"] = "active"
        timeline = [{"at": 0.0, "snapshot": st, "events": []}]
        code, res, _, _ = self.run_cli(
            "expect call.state==active within 5\n", timeline=timeline)
        blob = json.dumps(res)
        self.assertEqual(code, 0)
        self.assertNotIn("hunter2", blob)
        self.assertNotIn("hunter2_key", blob)

    def test_credential_fields_absent_even_if_door_returns_them(self):
        st = seen_tree()
        st["credentials"] = {"password": "doorpass", "apiKey": "door-key-xyz",
                             "authorized_keys": [{"privateKey": "door-priv"}]}
        st["session"]["authToken"] = "door-token-abc"
        st["nodes"][0]["text"] = "door message text"
        st["call"]["remoteNumber"] = "+15550100"
        st["call"]["remoteName"] = "Door Contact"
        timeline = [{"at": 0.0, "snapshot": st, "events": [
            audit_event(seq=1, payload={"password": "evpass"}),
            {"sequenceId": 2, "timestampMs": 1, "requestId": "r", "keyId": "k",
             "transport": "ADB_LOOPBACK", "action": "action.tap",
             "outcome": "ACCEPTED", "durationMs": 1,
             "secretField": "evsecret", "body": "evbody"}],
        }]
        code, res, txt, _ = self.run_cli(
            "expect call.state==active within 5\nassert session.active==true for 1\n",
            timeline=timeline)
        blob = json.dumps(res) + "\n" + txt
        for bad in ("doorpass", "door-key-xyz", "door-priv", "door-token-abc",
                    "door message text", "+15550100", "Door Contact", "evpass",
                    "evsecret", "evbody"):
            self.assertNotIn(bad, blob, bad)
        self.assertEqual(code, 0)

    def test_nested_secret_in_allowlisted_node_dropped_by_shape(self):
        st = seen_tree()
        st["nodes"][1]["ref"] = "-----BEGIN " "RSA PRIVATE KEY-----\nabc\n-----END " "RSA PRIVATE KEY-----"
        st["nodes"][1]["role"] = "super secret role"
        timeline = [{"at": 0.0, "snapshot": st, "events": []}]
        code, res, _, _ = self.run_cli(
            "expect nodes.main_status.enabled==true within 5\n", timeline=timeline)
        blob = json.dumps(res)
        self.assertEqual(code, 0)
        self.assertNotIn("BEGIN RSA", blob)
        self.assertNotIn("super secret role", blob)

    def test_scrub_stored_script_lines(self):
        steps = es_run.parse_script("act send token=plantedtok99\nnote hello\n")
        texts = [s["text"] for s in steps]
        self.assertNotIn("plantedtok99", " ".join(texts))
        self.assertIn("[REDACTED]", " ".join(texts))

    def test_events_before_capped_at_20(self):
        events = [audit_event(seq=i + 1, action="action.tap") for i in range(25)]
        timeline = [{"at": 0.0, "snapshot": {"line.status": "idle"},
                     "events": events}]
        code, res, _, _ = self.run_cli(
            "expect never.zz==1 within 1\n", timeline=timeline)
        self.assertEqual(code, 1)
        self.assertLessEqual(len(res["eventsBefore"]), 20)
        self.assertEqual(len(res["eventsBefore"]), 20)


class TestUsageErrors(RunnerCase):
    def test_unknown_verb_exit2(self):
        code, res, _, _ = self.run_cli("frobnicate x\n")
        self.assertEqual(code, 2)
        self.assertEqual(res["verdict"], "usage-error")

    def test_sleep_verb_absent_is_usage_error(self):
        code, res, _, _ = self.run_cli("sleep 5\n")
        self.assertEqual(code, 2)
        self.assertEqual(res["verdict"], "usage-error")

    def test_expect_missing_within_exit2(self):
        code, res, _, _ = self.run_cli("expect line.status==connected\n")
        self.assertEqual(code, 2)
        self.assertEqual(res["verdict"], "usage-error")

    def test_assert_missing_for_exit2(self):
        code, res, _, _ = self.run_cli("assert x==y\n")
        self.assertEqual(code, 2)
        self.assertEqual(res["verdict"], "usage-error")

    def test_bad_condition_exit2(self):
        code, res, _, _ = self.run_cli("expect justwords within 5\n")
        self.assertEqual(code, 2)
        self.assertEqual(res["verdict"], "usage-error")

    def test_missing_file_exit2(self):
        clock = es_run.FakeClock()
        transport = es_run.FakeTransport(es_run.DEFAULT_SCENARIO, clock)
        code = es_run.main(["run", os.path.join(self.tmp, "nope.es")],
                           transport=transport, clock=clock)
        self.assertEqual(code, 2)

    def test_bad_within_seconds_exit2(self):
        code, res, _, _ = self.run_cli("expect x==y within soon\n")
        self.assertEqual(code, 2)
        self.assertEqual(res["verdict"], "usage-error")


class TestNoExecNoSleep(RunnerCase):
    def test_script_text_never_executed(self):
        marker = os.path.join(self.tmp, "pwned-marker")
        code, res, _, _ = self.run_cli(
            "act $(touch %s)\nact `rm -rf /var/tmp/esrun-x`\nact | sh\nact ; echo hi\n"
            "act import os\nnote $(rm -rf /)\n" % marker)
        self.assertEqual(code, 2)  # unmapped door lines fail loudly
        self.assertFalse(os.path.exists(marker))
        with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "es_run.py"),
                  encoding="utf-8") as fh:
            src = fh.read()
        # no-exec inertness: POT script text is never eval'd/exec'd/os.system'd.
        # subprocess IS allowed and confined to EsRemoteCliTransport/_run_cli
        # (Option A: driving scripts/es-remote CLI per poll) -- never on script text.
        self.assertNotIn("os.system", src)
        self.assertNotIn("eval(", src)
        self.assertNotIn("exec(", src)

    def test_door_stub_names_507_door(self):
        stub = es_run.DoorTransportStub()
        for call in (lambda: stub.snapshot(), lambda: stub.events(),
                     lambda: stub.dispatch("act x")):
            try:
                call()
                self.fail("expected NotImplementedError")
            except NotImplementedError as exc:
                self.assertIn("507", str(exc))


class TestConditions(RunnerCase):
    def test_dotted_keys_and_numeric_compare(self):
        timeline = [{"at": 0.0, "snapshot": {"line.b.status": "registered",
                                            "bytes.sent": 3400}, "events": []}]
        code, res, _, _ = self.run_cli(
            "expect line.b.status==registered within 5\nassert bytes.sent==3400 for 1\n",
            timeline=timeline)
        self.assertEqual(code, 0)
        self.assertEqual(res["verdict"], "pass")

    def test_not_equal_condition(self):
        timeline = [{"at": 0.0, "snapshot": {"line.status": "idle"}, "events": []}]
        code, res, _, _ = self.run_cli(
            "expect line.status!=connected within 5\n", timeline=timeline)
        self.assertEqual(code, 0)
        self.assertEqual(res["verdict"], "pass")

    def test_quoted_value_with_spaces(self):
        timeline = [{"at": 0.0, "snapshot": {"note.txt": "hello world"}, "events": []}]
        code, res, _, _ = self.run_cli(
            'expect note.txt=="hello world" within 5\n', timeline=timeline)
        self.assertEqual(code, 0)


class TestNestedSeenTreeConditions(RunnerCase):
    def test_nested_call_state_pass(self):
        timeline = [{"at": 0.0, "snapshot": seen_tree(call={"state": "active"}),
                     "events": []}]
        code, res, _, _ = self.run_cli(
            "expect call.state==active within 5\n", timeline=timeline)
        self.assertEqual(code, 0)

    def test_nested_call_state_fail_timeout(self):
        timeline = [{"at": 0.0, "snapshot": seen_tree(call={"state": "idle"}),
                     "events": []}]
        code, res, _, _ = self.run_cli(
            "expect call.state==active within 2\n", timeline=timeline)
        self.assertEqual(code, 1)
        self.assertEqual(res["verdict"], "timeout")

    def test_nested_account_registration(self):
        timeline = [{"at": 0.0, "snapshot": seen_tree(
            accounts=[{"id": "sip-test", "registration": "registered"}]), "events": []}]
        code, res, _, _ = self.run_cli(
            "expect accounts.0.registration==registered within 5\n", timeline=timeline)
        self.assertEqual(code, 0)

    def test_nested_session_active(self):
        timeline = [{"at": 0.0, "snapshot": seen_tree(session={"active": True}),
                     "events": []}]
        code, res, _, _ = self.run_cli(
            "expect session.active==true within 5\n", timeline=timeline)
        self.assertEqual(code, 0)

    def test_node_ref_addressing_and_field(self):
        timeline = [{"at": 0.0, "snapshot": seen_tree(
            nodes=[{"ref": "main_status", "role": "Text", "enabled": True}]), "events": []}]
        code, res, _, _ = self.run_cli(
            "expect nodes.main_status.enabled==true within 5\n", timeline=timeline)
        self.assertEqual(code, 0)
        code2, _, _, _ = self.run_cli(
            "expect nodes.main_status.enabled==false within 5\n", timeline=timeline)
        self.assertEqual(code2, 1)

    def test_node_index_addressing(self):
        timeline = [{"at": 0.0, "snapshot": seen_tree(
            nodes=[{"ref": "a", "role": "Button"}, {"ref": "b", "role": "Tab"}]),
            "events": []}]
        code, res, _, _ = self.run_cli(
            "expect nodes.1.role==Tab within 5\n", timeline=timeline)
        self.assertEqual(code, 0)

    def test_flat_key_still_wins_when_present(self):
        timeline = [{"at": 0.0, "snapshot": {"call.state": "flatwin"}, "events": []}]
        code, res, _, _ = self.run_cli(
            "expect call.state==flatwin within 5\n", timeline=timeline)
        self.assertEqual(code, 0)


class TestHardStopFixes(RunnerCase):
    def test_door_toggle_line_rejected_and_never_dispatched(self):
        path = write_script(self.tmp, "toggle.es", "act mode on\nuse debug=yes\n")
        clock = es_run.FakeClock()
        transport = es_run.FakeTransport(es_run.DEFAULT_SCENARIO, clock)
        code = es_run.main(["run", path, "--result-dir", os.path.join(self.tmp, "o")],
                           transport=transport, clock=clock)
        self.assertEqual(code, 2)
        self.assertEqual(transport.door_log, [])

    def test_api_toggle_lines_rejected_pre_dispatch(self):
        path = write_script(self.tmp, "api.es",
                            "act api on\nuse json=enable\nact session.enable=true\n")
        clock = es_run.FakeClock()
        transport = es_run.FakeTransport(es_run.DEFAULT_SCENARIO, clock)
        code = es_run.main(["run", path, "--result-dir", os.path.join(self.tmp, "o2")],
                           transport=transport, clock=clock)
        self.assertEqual(code, 2)
        self.assertEqual(transport.door_log, [])

    def test_emergency_and_steve_lines_rejected(self):
        code, res, _, _ = self.run_cli("act dial 911\n")
        self.assertEqual(code, 2)
        code2, _, _, _ = self.run_cli("act Steve daily\n")
        self.assertEqual(code2, 2)

    def test_homoglyph_and_zwsp_secrets_scrubbed(self):
        blob_in = json.dumps({"note": "pass\u200bword hunter2", "tok": "\uff34\uff4f\uff4b\uff45\uff4e9"})
        out = es_run.scrub(json.loads(blob_in))
        flat = json.dumps(out)
        self.assertNotIn("pass", flat.replace("[REDACTED]", ""))
        self.assertIn("[REDACTED]", flat)

    def test_transliteration_key_folding(self):
        out = es_run.scrub({"p\u00e4ssword": "hunter2", "secret_key": "x",
                            "p\u00e6ssword": "y", "\u00dfecret": "z"})
        self.assertEqual(out.get("p\u00e4ssword"), "[REDACTED]")
        self.assertEqual(out.get("p\u00e6ssword"), "[REDACTED]")
        self.assertEqual(out.get("\u00dfecret"), "[REDACTED]")

    def test_transliteration_value_folding(self):
        out = es_run.scrub({"note": "p\u00e4ssword hunter2"})
        self.assertEqual(out["note"], "[REDACTED]")

    def test_pem_and_bearer_shapes_redacted_even_under_id_keys(self):
        out = es_run.scrub({"deviceId": "-----BEGIN " "RSA PRIVATE KEY-----\nabc\n-----END " "RSA PRIVATE KEY-----",
                            "keyId": "pub-keep-1",
                            "action": "token-refresh",
                            "callId": 12345})
        flat = json.dumps(out)
        self.assertIn("[REDACTED]", flat)
        self.assertIn("pub-keep-1", flat)
        self.assertIn("token-refresh", flat)
        self.assertNotIn("BEGIN RSA", flat)

    def test_secret_key_condition_redacted_in_first_deviation(self):
        timeline = [{"at": 0.0, "snapshot": {"password": "hunter2"}, "events": []}]
        code, res, _, _ = self.run_cli(
            "expect password==wrongval within 2\n", timeline=timeline)
        self.assertEqual(code, 1)
        fd = res["firstDeviation"]
        self.assertNotIn("hunter2", json.dumps(fd))
        self.assertIn("[REDACTED]", json.dumps(fd))

    def test_seconds_range_rejected(self):
        code, res, _, _ = self.run_cli("expect x==y within -5\n")
        self.assertEqual(code, 2)
        code2, _, _, _ = self.run_cli("expect x==y within 99999999\n")
        self.assertEqual(code2, 2)

    def test_transport_base_dispatch_raises(self):
        t = es_run.TransportBase()
        try:
            t.dispatch("act x")
            self.fail("expected raise")
        except NotImplementedError:
            pass

    def test_zero_within_checks_once(self):
        timeline = [{"at": 0.0, "snapshot": {"line.status": "connected"}, "events": []}]
        code, res, _, _ = self.run_cli(
            "expect line.status==connected within 0\n", timeline=timeline)
        self.assertEqual(code, 0)


class TestP0DefaultTransport(RunnerCase):
    def _fake_unreachable(self):
        es_run.set_probe(lambda *a, **k: False)
        self.addCleanup(es_run.set_probe, es_run.es_remote_probe)

    def test_default_refuses_without_door(self):
        self._fake_unreachable()
        path = write_script(self.tmp, "ok.es", "expect x==y within 1\n")
        code = es_run.main(["run", path, "--result-dir", os.path.join(self.tmp, "o")])
        self.assertEqual(code, 2)
        self.assertFalse(os.path.exists(os.path.join(self.tmp, "o", "result.json")))

    def test_default_refuses_message_names_door(self):
        self._fake_unreachable()
        path = write_script(self.tmp, "ok2.es", "expect x==y within 1\n")
        err = io.StringIO()
        old = sys.stderr
        sys.stderr = err
        try:
            es_run.main(["run", path])
        finally:
            sys.stderr = old
        self.assertIn("door", err.getvalue())
        self.assertIn("8477", err.getvalue())

    def test_demo_fake_flag_runs(self):
        path = write_script(self.tmp, "demo.es",
                            "expect line.status==connected within 5\n")
        rdir = os.path.join(self.tmp, "o3")
        code = es_run.main(["run", path, "--result-dir", rdir, "--demo-fake"])
        self.assertEqual(code, 0)
        with open(os.path.join(rdir, "result.json"), encoding="utf-8") as fh:
            res = json.load(fh)
        self.assertEqual(res["verdict"], "pass")

    def test_demo_fake_without_flag_fails_refusal(self):
        self._fake_unreachable()
        path = write_script(self.tmp, "demo2.es", "expect x==y within 1\n")
        code = es_run.main(["run", path])
        self.assertEqual(code, 2)

    def test_refusal_names_fake_port_not_real_connect(self):
        self._fake_unreachable()
        old_port = es_run.DOOR_PORT
        es_run.DOOR_PORT = 45999
        self.addCleanup(setattr, es_run, "DOOR_PORT", old_port)
        path = write_script(self.tmp, "port.es", "expect x==y within 1\n")
        err = io.StringIO()
        old = sys.stderr
        sys.stderr = err
        try:
            es_run.main(["run", path])
        finally:
            sys.stderr = old
        self.assertIn("45999", err.getvalue())
        self.assertIn("--demo-fake", err.getvalue())

    def test_default_reachable_picks_cli_transport_no_real_cli(self):
        es_run.set_probe(lambda *a, **k: True)
        self.addCleanup(es_run.set_probe, es_run.es_remote_probe)
        calls = {}

        class Recorder:
            def __init__(self, *a, **k):
                calls["made"] = True
            def snapshot(self):
                return {"v": 1, "session": {"active": True}}
            def events(self):
                return []
            def dispatch(self, line):
                calls["dispatch"] = line
        old_cls = es_run.EsRemoteCliTransport
        es_run.EsRemoteCliTransport = Recorder
        self.addCleanup(setattr, es_run, "EsRemoteCliTransport", old_cls)
        path = write_script(self.tmp, "reach.es", "act action.tap op=tap ref=b\nexpect session.active==true within 5\n")
        rdir = os.path.join(self.tmp, "reachout")
        code = es_run.main(["run", path, "--result-dir", rdir])
        self.assertEqual(code, 0)
        self.assertTrue(calls.get("made"))
        self.assertEqual(calls.get("dispatch"), "act action.tap op=tap ref=b")


class TestP0CliProbe(RunnerCase):
    def _fake_cli(self, code, out="", err=""):
        def fake_run(argv, timeout):
            return (code, out, err)
        old = es_run._run_cli
        es_run._run_cli = fake_run
        self.addCleanup(setattr, es_run, "_run_cli", old)

    def test_probe_exit0_reachable(self):
        self._fake_cli(0, out='{"active": true}')
        self.assertTrue(es_run.es_remote_probe(host="127.0.0.1", port=45998, timeout=0.5))

    def test_probe_exit1_refused_unreachable(self):
        self._fake_cli(1, err="error: connection refused to 127.0.0.1:45998")
        self.assertFalse(es_run.es_remote_probe(host="127.0.0.1", port=45998, timeout=0.5))

    def test_probe_exit1_errorbody_reachable_failclosed(self):
        self._fake_cli(1, err='{\n  "code": "REJECTED_SIGNATURE",\n  "message": "bad key"\n}')
        self.assertTrue(es_run.es_remote_probe(host="127.0.0.1", port=45998, timeout=0.5))

    def test_probe_exit2_cli_unusable_unreachable(self):
        self._fake_cli(2, err="error: key file not found (run 'keygen' first)")
        self.assertFalse(es_run.es_remote_probe(host="127.0.0.1", port=45998, timeout=0.5))

    def test_probe_timeout_unreachable(self):
        def boom(argv, timeout):
            raise es_run.DoorNotReachable("es-remote CLI timed out")
        old = es_run._run_cli
        es_run._run_cli = boom
        self.addCleanup(setattr, es_run, "_run_cli", old)
        self.assertFalse(es_run.es_remote_probe(host="127.0.0.1", port=45998, timeout=0.5))


class TestP0Backoff(RunnerCase):
    def test_backoff_advances_virtual_clock_bounded_polls(self):
        t0 = time.monotonic()
        code, res, _, _ = self.run_cli(
            "expect never.true==1 within 10\n", timeline=[
                {"at": 0.0, "snapshot": {"never.true": "no"}, "events": []}])
        elapsed = time.monotonic() - t0
        self.assertEqual(code, 1)
        self.assertEqual(res["verdict"], "timeout")
        self.assertLess(elapsed, 5.0)
        at = res["firstDeviation"]["at"]
        self.assertLessEqual(at, 10.0 + 0.6)
        self.assertGreaterEqual(at, 9.0)

    def test_backoff_delay_schedule(self):
        bo = es_run.PollBackoff(0.05, 0.5)
        delays = [bo.next() for _ in range(8)]
        self.assertEqual(delays[0], 0.05)
        self.assertEqual(delays[1], 0.1)
        self.assertEqual(delays[-1], 0.5)


class TestP0EchoRule(RunnerCase):
    def test_script_literal_full_number_redacted_in_first_deviation(self):
        timeline = [{"at": 0.0, "snapshot": {"flag": "off"}, "events": []}]
        code, res, _, _ = self.run_cli(
            "expect flag==5551234567 within 1\n", timeline=timeline)
        fd = res["firstDeviation"]
        blob = json.dumps(fd)
        self.assertNotIn("5551234567", blob)
        self.assertIn("[REDACTED]", blob)

    def test_contact_name_actual_under_node_text_redacted(self):
        st = seen_tree()
        st["nodes"][0]["text"] = "Alice Smith"
        timeline = [{"at": 0.0, "snapshot": st, "events": []}]
        code, res, _, _ = self.run_cli(
            "expect nodes.main_status.text==zzz within 1\n", timeline=timeline)
        fd = res["firstDeviation"]
        blob = json.dumps(fd)
        self.assertNotIn("Alice Smith", blob)
        self.assertIn("[REDACTED]", blob)

    def test_allowlisted_leaf_echo_kept_shape_safe(self):
        st = seen_tree(call={"state": "held"})
        timeline = [{"at": 0.0, "snapshot": st, "events": []}]
        code, res, _, _ = self.run_cli(
            "expect call.state==active within 1\n", timeline=timeline)
        fd = res["firstDeviation"]
        self.assertEqual(fd["actual"], "held")

    def test_result_dir_scan_clean(self):
        st = seen_tree()
        st["password"] = "scanpass"
        timeline = [{"at": 0.0, "snapshot": st, "events": [
            audit_event(seq=1, payload={"k": "scanbody"})]}]
        rdir = os.path.join(self.tmp, "scanout")
        path = write_script(self.tmp, "scan.es",
                            "act action.text op=text_input ref=f value=scantok\nnote secret note here\n"
                            "expect call.state==active within 1\n")
        clock = es_run.FakeClock()
        transport = es_run.FakeTransport(timeline, clock)
        es_run.main(["run", path, "--result-dir", rdir], transport=transport, clock=clock)
        blob = ""
        for root, _, files in os.walk(rdir):
            for f in files:
                with open(os.path.join(root, f), encoding="utf-8", errors="replace") as fh:
                    blob += fh.read()
        for bad in ("scanpass", "scanbody", "scantok", "Alice Smith"):
            self.assertNotIn(bad, blob, bad)



class TestP0SeatCFixes(RunnerCase):
    """Regression tests folding seat-C diff-review BLOCKERs/RISKs (hermetic)."""

    def test_refused_dispatch_fails_script_exit1(self):
        class RefuseTr(es_run.TransportBase):
            def snapshot(self):
                return {"session": {"active": True}}
            def events(self):
                return []
            def dispatch(self, line):
                raise es_run.DoorRefused("door refused act (exit 1) fail-closed")
        path = write_script(self.tmp, "ref.es", "act action.tap op=tap ref=b\nexpect session.active==true within 5\n")
        rdir = os.path.join(self.tmp, "refout")
        code = es_run.main(["run", path, "--result-dir", rdir],
                           transport=RefuseTr(), clock=es_run.FakeClock())
        self.assertEqual(code, 1)
        res = json.load(open(os.path.join(rdir, "result.json")))
        self.assertEqual(res["verdict"], "fail")
        self.assertEqual(res["firstDeviation"]["condition"], "door refused action")

    def test_bare_tokens_fail_closed_usage_error(self):
        t = es_run.EsRemoteCliTransport(run=lambda argv, timeout: (0, "{}", ""))
        with self.assertRaises(es_run.EsUsageError):
            t.dispatch("act call peer extraword")

    def test_concatenated_secrets_never_reach_artifact(self):
        st = {"v": 1, "revision": "cap-1", "screen": "supersecretpassword",
              "dialogStack": ["password123"],
              "nodes": [{"ref": "password123", "role": "supersecretpassword"}],
              "call": {"state": "active"},
              "accounts": [{"id": "authtoken123"}],
              "session": {"active": True}}
        evs = [{"sequenceId": 1, "timestampMs": 1, "requestId": "password123",
                "keyId": "supersecretpassword", "transport": "ADB_LOOPBACK",
                "action": "supersecretpassword", "outcome": "ACCEPTED", "durationMs": 1}]
        tl = [{"at": 0.0, "snapshot": st, "events": evs}]
        clock = es_run.FakeClock()
        transport = es_run.FakeTransport(tl, clock)
        path = write_script(self.tmp, "cat.es", "expect session.active==true within 5\n")
        rdir = os.path.join(self.tmp, "catout")
        es_run.main(["run", path, "--result-dir", rdir], transport=transport, clock=clock)
        blob = ""
        for root, _, files in os.walk(rdir):
            for f in files:
                blob += open(os.path.join(root, f), encoding="utf-8", errors="replace").read()
        for bad in ("supersecretpassword", "password123", "authtoken123"):
            self.assertNotIn(bad, blob, bad)

    def test_homoglyph_dial_rejected_pre_dispatch(self):
        self.assertFalse(es_run.door_command_allowed("act diаl peer"))
        self.assertFalse(es_run.door_command_allowed("act dial 911"))
        self.assertTrue(es_run.door_command_allowed("act call peer"))

    def test_probe_json_errorbody_reachable_even_with_device_words(self):
        def f_json(argv, timeout):
            return (1, "", '{\n "code": "X",\n "message": "no device paired"\n}')
        old = es_run._run_cli
        es_run._run_cli = f_json
        self.addCleanup(setattr, es_run, "_run_cli", old)
        self.assertTrue(es_run.es_remote_probe(host="127.0.0.1", port=45998, timeout=0.5))
        def f_refused(argv, timeout):
            return (1, "", "error: connection refused to 127.0.0.1:45998")
        es_run._run_cli = f_refused
        self.assertFalse(es_run.es_remote_probe(host="127.0.0.1", port=45998, timeout=0.5))


HERE = os.path.dirname(os.path.abspath(__file__))


def es_remote_parser():
    """The real scripts/es-remote argument parser."""
    loader = importlib.machinery.SourceFileLoader("es_remote_cli", os.path.join(HERE, "es-remote"))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    mod = importlib.util.module_from_spec(spec)
    sys.modules[loader.name] = mod
    loader.exec_module(mod)
    return mod.build_parser()


class TestReviewFixes(RunnerCase):
    TAP = "act action.tap op=tap ref="

    def sent(self, key_path=None):
        argvs = []
        t = es_run.EsRemoteCliTransport(
            key_path=key_path, run=lambda argv, timeout: argvs.append(argv) or (0, '{"v":1}', ""))
        t.dispatch(self.TAP + "main_status")
        t.snapshot()
        return [es_remote_parser().parse_args(a[2:]) for a in argvs]

    def test_argv_parses_with_real_es_remote_parser(self):
        raw, seen = self.sent()
        self.assertEqual(raw.action, "action.tap")
        self.assertEqual(json.loads(raw.payload), {"op": "tap", "ref": "main_status"})
        self.assertEqual(seen.cmd, "seen")

    def test_key_only_passed_when_supplied(self):
        self.assertIsNone(self.sent()[0].key)  # ES_REMOTE_KEY is not overridden
        self.assertEqual(self.sent("/k/key.json")[0].key, "/k/key.json")
        seen = []
        es_run.set_probe(lambda h, p, t, key=None: seen.append(key) or False)
        self.addCleanup(es_run.set_probe, es_run.es_remote_probe)
        path = write_script(self.tmp, "k.es", self.TAP + "b\n")
        self.assertEqual(es_run.main(["run", path, "--key", "/k/key.json"]), 2)
        self.assertEqual(seen, ["/k/key.json"])
        self.assertFalse(hasattr(es_run, "ensure_probe_key"))

    def test_missing_key_never_passes(self):
        for cond in ("no.such!=x", 'no.such==""'):
            self.assertFalse(es_run.condition_holds({}, *es_run.parse_condition(cond))[0], cond)

    def test_exit2_leaves_no_stale_pass(self):
        rdir = os.path.join(self.tmp, "out")
        self.assertEqual(self.run_cli(self.TAP + "b\n")[1]["verdict"], "pass")

        class Gone(es_run.TransportBase):
            def snapshot(self):
                raise es_run.DoorNotReachable("gone")
        path = write_script(self.tmp, "g.es", "expect a==1 within 1\n")
        self.assertEqual(es_run.main(["run", path, "--result-dir", rdir], transport=Gone()), 2)
        self.assertFalse(os.path.exists(os.path.join(rdir, "result.json")))

    def test_late_failure_keeps_computed_fail(self):
        class Dies(es_run.TransportBase):
            calls = 0

            def snapshot(self):
                self.calls += 1
                if self.calls > 2:
                    raise es_run.DoorNotReachable("gone")
                return {"a": 2}

            def events(self):
                return []
        path = write_script(self.tmp, "l.es", "assert a==1 for 1\n")
        rdir = os.path.join(self.tmp, "late")
        self.assertEqual(es_run.main(["run", path, "--result-dir", rdir], transport=Dies()), 1)
        with open(os.path.join(rdir, "result.json"), encoding="utf-8") as fh:
            self.assertEqual(json.load(fh)["verdict"], "fail")

    def test_free_text_leaves_never_echoed(self):
        for key in ("nodes.n.contentDescription", "nodes.n.stateDescription",
                    "accounts.a.lastRegisterError", "nodes.n.hint"):
            state = {}
            leaf = key.rsplit(".", 1)[1]
            state[key.split(".")[0]] = [{"ref": key.split(".")[1], leaf: "Alice Smith"}]
            _, res, txt, _ = self.run_cli(
                "expect %s==Bob Jones within 1\n" % key,
                timeline=[{"at": 0.0, "snapshot": state, "events": []}])
            for pii in ("Alice", "Bob Jones"):
                self.assertNotIn(pii, json.dumps(res) + txt, key)

    def test_emergency_blocked_before_any_dispatch(self):
        keys = lambda n: "".join(self.TAP + "dialpad_key_%s\n" % d for d in n)
        text = "act action.text op=text_input ref=f value=%s\n"
        scripts = [text % n for n in ("112", "999", "9-1-1", "tel:112", "*%23112", "9 1 1", "111")]
        scripts += [keys("112"), keys("999"), keys("911"),
                    keys("08") + self.TAP + "dialpad_single_pill_call_button\n"]
        for script in scripts:
            t = es_run.FakeTransport(es_run.DEFAULT_SCENARIO, es_run.FakeClock())
            with self.assertRaisesRegex(es_run.EsUsageError, "emergency", msg=script):
                es_run.run_script(write_script(self.tmp, "e.es", script), t, t.clock)
            self.assertEqual(t.door_log, [])
        es_run.check_door_lines(es_run.parse_script(keys("0800555") + text % "5551120"))

    def test_guard_covers_kotlin_set(self):
        path = os.path.join(HERE, "..", "feature-api", "src", "remoteControlFull", "kotlin", "org",
                            "evensteven", "remotecontrol", "RemoteControlEnvelopeGuard.kt")
        with open(path, encoding="utf-8") as fh:
            body = re.search(r"EMERGENCY_NUMBERS = setOf\((.*?)\)", fh.read(), re.S).group(1)
        for number in re.findall(r'"(\d+)"', body):
            self.assertTrue(es_run.is_emergency(number), number)

    def test_unmapped_lines_fail_loudly(self):
        for line in ("use line=test", "act call peer", "act hangup", "act action.tap ref=b"):
            with self.assertRaises(es_run.EsUsageError, msg=line):
                es_run.check_door_lines(es_run.parse_script(line))

    def test_examples_use_real_door_lines(self):
        for name in ("pass", "fail"):
            with open(os.path.join(HERE, "es_run_examples", name + ".es"), encoding="utf-8") as fh:
                es_run.check_door_lines(es_run.parse_script(fh.read()))
