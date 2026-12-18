"""Pins the CALL_SCREENING resume re-check and the exactly-once respond site.

The screening role is independent of the dialer role and RoleManager has no
public role-holder listener, so MainActivity must re-read it on every resume.
The screening service must keep exactly one respondToCall site, gated by the
per-call ScreeningRespondOnce guard.

These are wiring checks only: the pure behavior is covered by
ScreeningRespondOnceTest and ScreeningRoleActionTest.
"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/java/org/evensteven/phone"
MAIN = (SRC / "ui/MainActivity.kt").read_text()
DIALER = (SRC / "telecom/DefaultDialerHelper.kt").read_text()
SERVICE = (SRC / "telecom/ScreeningCallScreeningService.kt").read_text()
GATE = (SRC / "telecom/ScreeningRespondOnce.kt").read_text()


class ScreeningResumeWiring(unittest.TestCase):
    def test_initial_role_state_uses_the_shared_snapshot_and_decision(self):
        self.assertIn("var screeningRoleAction by remember", MAIN)
        self.assertIn(
            "decideScreeningRoleAction(DefaultDialerHelper.callScreeningRoleState(context))",
            MAIN,
        )

    def test_resume_rechecks_the_call_screening_role(self):
        resume = MAIN.split("Lifecycle.Event.ON_RESUME", 1)[1].split(
            "onAppForeground", 1)[0]
        self.assertIn("DefaultDialerHelper.callScreeningRoleState(context)", resume)
        self.assertIn("decideScreeningRoleAction", resume)
        # The screening re-check never requests the dialer role or permissions.
        self.assertNotIn("createRequestDefaultDialerIntent", resume)
        self.assertNotIn("permissionsLauncher", resume)

    def test_screening_role_request_never_touches_the_dialer_role(self):
        request = DIALER.split(
            "fun createRequestCallScreeningRoleIntent", 1)[1].split(
            "// The broadcast triggers", 1)[0]
        self.assertIn("ROLE_CALL_SCREENING", request)
        self.assertNotIn("ROLE_DIALER", request)
        self.assertNotIn("ACTION_CHANGE_DEFAULT_DIALER", request)

    def test_service_has_one_gated_respond_site(self):
        self.assertEqual(1, SERVICE.count("respondToCall("))
        self.assertIn("respondOnce.onScreenCall(", SERVICE)
        self.assertLess(
            SERVICE.index("respondOnce.onScreenCall("),
            SERVICE.index("respondToCall("),
        )
        self.assertNotIn("allowCallResponse", SERVICE)

    def test_gate_retains_call_identities_with_a_bound(self):
        self.assertIn("class ScreeningRespondOnce", GATE)
        self.assertIn("maxRetainedCallIds", GATE)
        self.assertIn("DEFAULT_MAX_RETAINED_CALL_IDS", GATE)


if __name__ == "__main__":
    unittest.main()
