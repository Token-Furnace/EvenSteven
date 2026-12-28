"""Exercise test-channel gates without writing to GitHub."""
import copy
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).parent))
import everyday as e

SHA = "1" * 40
APK = "2" * 64
OLD = "3" * 64


def pair(case):
    test = dict(case=case, seat_job="400-test-111", worker="test", target="emulator",
                commit=SHA, apk=APK, free=True, black_box=True, route="furnace-h seat",
                receipt_sha256="4" * 64, verdict="PASS")
    if case == "upgrade":
        test.update(data_retained=True, previous_apk=OLD, in_place=True)
    check = dict(test, seat_job="401-check-112", worker="check", checked_job=test["seat_job"], verdict="AGREE",
                 checked_sha256=test["receipt_sha256"], receipt_sha256="5" * 64)
    return dict(run=test, check=check)


class Everyday(unittest.TestCase):
    def test_workflow_and_promotion_pin_exactly_one_certificate(self):
        workflow = (Path(__file__).resolve().parents[1] / ".github/workflows/everyday.yml").read_text()
        start = workflow.index("          expected=" + e.CERT)
        end = workflow.index('          echo "digest=', start)
        check = textwrap.dedent(workflow[start:end])
        old = "Signer #1 certificate SHA-256 digest: " + e.CERT
        new = "V3.0 Signer: certificate SHA-256 digest: " + e.CERT
        with tempfile.TemporaryDirectory() as folder:
            for output in (old, new, "", new.replace(e.CERT, APK), old + "\n" + new,
                           new + "\n" + old.replace(e.CERT, APK), old.replace("#1", "#2"), new + "0"):
                with self.subTest(output=output):
                    Path(folder, "signer").write_text(output + "\n")
                    result = subprocess.run(["bash", "-ec", check], cwd=folder, capture_output=True, text=True)
                    if output in (old, new):
                        self.assertEqual(0, result.returncode, result.stderr)
                        e.verify_signer(output)
                    else:
                        self.assertNotEqual(0, result.returncode)
                        if output:
                            self.assertIn(output, result.stdout)
                        with self.assertRaises(SystemExit):
                            e.verify_signer(output)

    def test_exact_suite(self):
        # Independent acceptance list from the approved test inventory.
        expected = set("""
            J36-01-APP J36-02-APP J36-04-APP J36-05-APP J36-06-APP J36-07-APP J36-08-SIM J36-09-APP
            J05-01-SIM J05-10-SIP J09-01-SIM J09-05-SIP J27-01-SIM J31-01-SIM J31-01-SIP
            J31-04-SIM J37-01-SIP J31-09-SIM
        """.split())
        self.assertEqual(expected, e.CASES)
        valid = {k: pair(k) for k in e.CASES | {"upgrade"}}
        e.evidence(valid, SHA, APK, OLD)
        for name in valid:
            with self.assertRaises(SystemExit):
                e.evidence({k: v for k, v in valid.items() if k != name}, SHA, APK, OLD)
        for role, field, value in [
            ("run", "free", False), ("run", "verdict", "SETUP"),
            ("check", "checked_job", "401-test-110"), ("check", "worker", "test"), ("check", "seat_job", "400-test-111"),
            ("check", "verdict", "UNSURE"), ("check", "checked_sha256", OLD),
            ("run", "target", "S25"), ("run", "commit", "0"*40), ("run", "apk", OLD),
            ("run", "in_place", False), ("run", "data_retained", False),
            ("run", "previous_apk", APK), ("run", "case", "J31-01 SIP"),
        ]:
            invalid = copy.deepcopy(valid)
            invalid["upgrade"][role][field] = value
            with self.subTest(field=field), self.assertRaises(SystemExit):
                e.evidence(invalid, SHA, APK, OLD)

    def test_no_calendar_beta_or_duplicate(self):
        draft = dict(tag_name=e.FIRST, draft=True, prerelease=True, target_commitish=SHA, published_at="1")
        self.assertEqual(e.plan([draft], "alpha", SHA), (e.FIRST, None))
        published = dict(draft, draft=False)
        self.assertIsNone(e.plan([published], "alpha", SHA))
        self.assertEqual(e.plan([published], "alpha", "b"*40)[0], "v1.2.0-alpha.2")
        for channel in ("beta", "rc", "production"):
            with self.assertRaises(SystemExit):
                e.plan([published], channel, SHA)

    @patch.object(e, "green")
    @patch.object(e, "api")
    def test_blocker(self, api, green):
        api.side_effect = [{"name": "beta: blocker"}, []]
        e.beta_gate(SHA)
        self.assertIn("beta%3A%20blocker", api.call_args.args[0])
        api.side_effect = [{"name": "beta: blocker"}, [{"number": 1513}]]
        with self.assertRaises(SystemExit):
            e.beta_gate(SHA)

    @patch.object(e, "api")
    def test_ci(self, api):
        for outcome in ("success", "failure", None):
            api.return_value = {"workflow_runs": [{"head_sha": SHA, "conclusion": outcome}]}
            if outcome == "success":
                e.green(SHA)
            else:
                with self.assertRaises(SystemExit):
                    e.green(SHA)

    def test_controller_reads_real_files_and_rejects_replayed_reports(self):
        import hashlib
        import json
        import re
        import tempfile
        from unittest.mock import Mock

        h = Mock()
        h.JOB = re.compile(r"\d{3}-[a-z0-9]+-\d+")
        check, job = "401-check-222", "400-test-111"
        routes = {"test": {"free": ["provider"]}, "check": {"free": ["other"]}}
        h.job_overlap.return_value = False
        h.job_end.return_value = (999, "seen")
        h.pve.return_value = Mock(returncode=0, stdout='{"calls":1,"by":{"provider":{"cost":0}}}\n@@END\n')
        h.checked_job.side_effect = lambda j: job if j == check else ""
        h.check_verdict.return_value = ("AGREE", "")
        case = "J36-01-APP"
        with tempfile.TemporaryDirectory() as folder:
            h.H = Path(folder)
            h.saved_dir.return_value = h.H
            for j, route in ((job, "provider"), (check, "other")):
                d = h.H / "jobs" / j
                d.mkdir(parents=True)
                (d / "seen").write_text("exit 0")
                (d / "launch.json").write_text('{"kind":"ct","needs":"emulator:ui"}')
                (d / "door.jsonl").write_text(json.dumps(dict(model="furnace/"+j.split("-")[1],
                                                             state="ok", route=route)))
            report = h.H / "beta-results.json"
            result = dict(case=case, verdict="PASS", black_box=True, commit=SHA,
                          apk=APK, proof="frame.png", proof_sha256=OLD)
            report.write_text(json.dumps({case: result}))
            digest = hashlib.sha256(report.read_bytes()).hexdigest()
            h.check_inputs.return_value = ({"theirs/beta-results.json": ("result", report, digest, 100),
                                             "theirs/frame.png": ("result", None, OLD, 4)}, "")
            h._job_text.return_value = f"AGREE\n{case} {digest}".encode()
            self.assertEqual(e.collect(h, {case: check}, routes)[case]["check"]["checked_job"], job)
            h.check_verdict.return_value = ("UNSURE", "")
            with self.assertRaises(SystemExit):
                e.collect(h, {case: check}, routes)
            h.check_verdict.return_value = ("AGREE", "")
            report.write_text("{}")
            with self.assertRaises(SystemExit):
                e.collect(h, {case: check}, routes)

    @patch.dict(e.os.environ, EXPECTED_TAG=e.FIRST)
    @patch.object(e, "api")
    def test_missing_draft_and_conflicting_tag(self, api):
        with self.assertRaisesRegex(SystemExit, "missing approved"):
            e.publish([], e.FIRST, None, SHA)
        api.assert_not_called()
        api.return_value = []
        e.check_tag(e.FIRST, SHA)
        api.return_value = [{"ref": "refs/tags/" + e.FIRST, "object": {"type": "commit", "sha": SHA}}]
        e.check_tag(e.FIRST, SHA)
        with self.assertRaisesRegex(SystemExit, "immutable"):
            e.check_tag(e.FIRST, "f"*40)
        with self.assertRaisesRegex(SystemExit, "test tags"):
            e.check_tag("v1.2.0", SHA)

    @patch.object(e, "api")
    def test_newest_green_ancestor(self, api):
        runs = [dict(head_sha=k * 40, conclusion=v) for k, v in
                [("a", None), ("b", "failure"), ("c", "success"), ("1", "success")]]
        api.side_effect = [{"workflow_runs": runs}, {"status": "diverged"}, {"status": "ahead"},
                           {"status": "identical"}, {"status": "behind"}]
        self.assertEqual(SHA, e.newest_green())
        e.current(SHA)
        with self.assertRaisesRegex(SystemExit, "left main"):
            e.current(SHA)

    @patch.object(e, "stage")
    @patch.object(e, "api")
    @patch.object(Path, "read_bytes", return_value=b"test")
    def test_bounded_notes(self, read, api, stage):
        first = dict(tag_name=e.FIRST, prerelease=True, body=(
            "WARNING Help wanted Security issues\n## Install and verify\nobsolete"))
        with patch.dict(e.os.environ, EXPECTED_TAG=e.FIRST,
                        SMOKED_SHA256=e.hashlib.sha256(b"test").hexdigest()):
            api.return_value = {"status": "ahead"}
            e.publish([first], e.FIRST, None, SHA)
            api.assert_called_once()
            body = stage.call_args.args[5]
            self.assertIn("compare/2288b4308", body)
            self.assertNotIn("obsolete", body)
            self.assertIn("separate app", body)
            tag = "v1.2.0-alpha.2"
            e.os.environ["EXPECTED_TAG"] = tag
            api.side_effect = [{"status": "ahead"}, {"body": "merged PR 🧪\n" * 20000}]
            e.publish([first], tag, first, SHA)
            self.assertEqual(api.call_args.kwargs["previous_tag_name"], e.FIRST)
            body = stage.call_args.args[5]
            self.assertLess(len(body.encode()), 120000)
            self.assertIn("merged PR", body)
            self.assertIn(e.CERT, body)
            self.assertIn("full comparison", body)

    def test_reserved_tag_does_not_get_reused(self):
        self.assertEqual(e.plan([], "alpha", SHA, [e.FIRST, "v1.2.0-beta.9"])[0], "v1.2.0-alpha.2")

    @patch.object(e, "check_tag")
    @patch.object(e.subprocess, "run")
    @patch.object(e, "api")
    def test_only_replace_our_unpublished_asset(self, api, upload, check):
        from unittest.mock import Mock, call
        apk = Path("evensteven-" + e.FIRST + ".apk")
        asset = dict(id=5, name=apk.name, digest="sha256:" + OLD, uploader={"login":"github-actions[bot]"})
        draft = dict(id=7, draft=True, prerelease=True, assets=[asset], tag_name=e.FIRST,
                     body="<!-- everyday-test -->", target_commitish=SHA)
        gate = Mock()
        for bad in (dict(draft, draft=False), dict(draft, body="other"),
                    dict(draft, assets=[dict(asset, uploader={"login":"other"})])):
            api.return_value = bad
            with self.assertRaises(SystemExit):
                e.stage([draft], e.FIRST, SHA, apk, APK, "notes", gate)
            self.assertNotIn(call("releases/assets/5", "DELETE"), api.call_args_list)
        upload.assert_not_called()
        api.side_effect = [draft, None, dict(draft, assets=[]),
                           dict(draft, assets=[dict(asset, digest="sha256:" + APK)]),
                           dict(draft, draft=False, html_url="fixture"), {"sha": SHA}]
        e.stage([draft], e.FIRST, SHA, apk, APK, "notes", gate)
        self.assertIn(call("releases/assets/5", "DELETE"), api.call_args_list)
        upload.assert_called_once()
