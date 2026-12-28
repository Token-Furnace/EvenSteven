"""Exercise test-channel gates without writing to GitHub."""
import copy
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).parent))
import everyday as e

SHA = "1" * 40
APK = "2" * 64
OLD = "3" * 64


def pair(case):
    test = dict(case=case, seat_job="400-test-111", worker="tester", target="emulator",
                commit=SHA, apk=APK, free=True, black_box=True, route="furnace-h seat",
                receipt_sha256="4" * 64, verdict="PASS")
    if case == "upgrade":
        test.update(data_retained=True, previous_apk=OLD, in_place=True)
    check = dict(test, seat_job="401-check-112", worker="checker", verdict="AGREE",
                 checked_sha256=test["receipt_sha256"], receipt_sha256="5" * 64)
    return dict(run=test, check=check)


class Everyday(unittest.TestCase):
    def test_exact_suite(self):
        self.assertEqual(18, len(e.CASES))
        valid = {k: pair(k) for k in e.CASES | {"upgrade"}}
        e.evidence(valid, SHA, APK, OLD)
        for name in valid:
            with self.assertRaises(SystemExit):
                e.evidence({k: v for k, v in valid.items() if k != name}, SHA, APK, OLD)
        for role, field, value in [
            ("run", "free", False), ("run", "verdict", "SETUP"),
            ("check", "worker", "tester"), ("check", "seat_job", "400-test-111"),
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
