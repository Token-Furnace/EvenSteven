"""Issue #35/#36 screening UI wiring guardrails.

Pins the role-offer separation (screening launcher re-reads only the
screening role; no dialer/call-log side effects), the resume recheck, and
the replace-all settings writes (copy from the current persisted config,
never a fresh ScreeningConfig built in UI code).
"""
from pathlib import Path
import re
import subprocess
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/java/org/evensteven/phone"
MAIN = (SRC / "ui/MainActivity.kt").read_text()
SHEET = (SRC / "ui/settings/LinesAndSettingsSheet.kt").read_text()
NETWORK = (SRC / "ui/settings/SettingsNetworkSections.kt").read_text()
SCREENING_UI = (SRC / "ui/settings/SettingsScreeningSections.kt").read_text()
UI_FILES = {
    "MainActivity.kt": MAIN,
    "LinesAndSettingsSheet.kt": SHEET,
    "SettingsNetworkSections.kt": NETWORK,
    "SettingsScreeningSections.kt": SCREENING_UI,
}
BASE = "e449a92b1"  # PR #1363's base: includes all landed manifest changes; guard tracks changes introduced by this PR, screening shape still hermetically checked below
ANDROID = "{http://schemas.android.com/apk/res/android}"
DISCLAIMER = (
    r"Screens SIP calls, and cellular calls that Android passes to EvenSteven.\n"
    r"Calls may still ring when contacts access, the screening role, or "
    r"caller details are unavailable.\nContacts only applies to cellular calls.\n"
    r"Outgoing calls are not screened.\nAll calls ring for 48 hours after an "
    r"emergency call made with EvenSteven."
)


class ScreeningUiWiring(unittest.TestCase):
    def test_screening_launcher_only_rechecks_role_state(self):
        # SMS has its own role result and can ask for contacts after agreement.
        # Bound this check to screening and fail if either launcher disappears.
        start = MAIN.index("val screeningRoleLauncher =")
        end = MAIN.index("val smsRoleLauncher =", start)
        block = MAIN[start:end]
        self.assertIn("decideScreeningRoleAction", block)
        self.assertIn("DefaultDialerHelper.callScreeningRoleState(context)", block)
        for forbidden in ("_CALL_LOG", "createRequestDefaultDialerIntent",
                          "permissionsLauncher", "refreshAll", "isDefaultDialer"):
            self.assertNotIn(forbidden, block)

    def test_resume_and_request_recheck_screening_role(self):
        resume = MAIN.split("Lifecycle.Event.ON_RESUME", 1)[1].split(
            "onAppForeground", 1)[0]
        self.assertIn("DefaultDialerHelper.callScreeningRoleState(context)", resume)
        self.assertIn("decideScreeningRoleAction", resume)
        request = MAIN.split("val requestScreeningRole", 1)[1].split(
            "val handleListTap", 1)[0]
        self.assertIn("decideScreeningRoleAction", request)
        self.assertIn("ScreeningRoleAction.REQUEST_SCREENING", request)
        self.assertIn("createRequestCallScreeningRoleIntent", request)
        # Samsung path: unavailable-but-supported goes to system settings,
        # launched through the SAME screening-only launcher.
        self.assertIn("ScreeningRoleAction.OPEN_DEFAULT_APPS_SETTINGS", request)
        self.assertIn("DefaultDialerHelper.createDefaultAppsSettingsIntent()", request)
        self.assertEqual(2, request.count("screeningRoleLauncher.launch"))
        self.assertNotIn("createRequestDefaultDialerIntent", request)
        self.assertNotIn("_CALL_LOG", request)

    def test_settings_intent_helper_keeps_role_request_gated(self):
        helper = (SRC / "telecom/DefaultDialerHelper.kt").read_text()
        self.assertIn("fun createDefaultAppsSettingsIntent(): Intent", helper)
        self.assertIn("Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS", helper)
        role_intent = helper.split(
            "fun createRequestCallScreeningRoleIntent", 1)[1].split(
            "fun createDefaultAppsSettingsIntent", 1)[0]
        self.assertIn("isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)", role_intent)
        self.assertIn("createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING)",
                      role_intent)

    def test_role_offer_banner_gating(self):
        self.assertIn("fun CallScreeningBanner", NETWORK)
        # Floor 33 (#851): the unsupported-SDK branch is gone; pinned absent
        # so it cannot be reintroduced.
        self.assertNotIn("ScreeningRoleAction.UNAVAILABLE", NETWORK)
        self.assertIn("ScreeningRoleAction.ALREADY_HELD", NETWORK)
        # Button shows for both request paths; same reused CTA string.
        self.assertIn("ScreeningRoleAction.REQUEST_SCREENING", NETWORK)
        self.assertIn("ScreeningRoleAction.OPEN_DEFAULT_APPS_SETTINGS", NETWORK)
        self.assertIn("R.string.screening_role_action", NETWORK)
        self.assertIn("screeningRoleAction = screeningRoleAction", MAIN)
        self.assertIn("CallScreeningBanner(", SHEET)

    def test_settings_writes_copy_from_current_config(self):
        # Every write starts from the persisted config, directly or through a local
        # read from it, so no toggle can put back an old value of another field.
        current = "app.settingsRepository.current.screeningConfig"
        writes = re.findall(r"\bsetScreeningConfig\(\s*([\w.]+)", MAIN)
        self.assertGreaterEqual(len(writes), 3)
        for write in writes:
            with self.subTest(write=write):
                self.assertTrue(write == "config.copy" or write.startswith(current + "."), write)
        for source in re.findall(r"\bval config = (.+)", MAIN):
            self.assertEqual(source.strip(), current)
        self.assertIn("copy(enabled = enabled)", MAIN)
        for rule, value in (("NOT_CONTACT", "rejectUnknown"), ("HIDDEN", "rejectWithheld")):
            self.assertIn(
                f"app.settingsRepository.current.screeningConfig.rejectingOnAllLines(CallRule.{rule}, {value})", MAIN)
        self.assertIn("explicitDeny = deny", MAIN)
        self.assertIn("explicitAllow = allow", MAIN)

    def test_sms_settings_writes_copy_from_current_config(self):
        writes = re.findall(
            r"setSmsScreeningConfig\(\s*app\.settingsRepository\.current\.smsScreeningConfig\.copy\(",
            MAIN)
        self.assertGreaterEqual(len(writes), 3)
        # Each toggle lambda must copy exactly its own field out of the
        # current persisted config (replace-all write); bind the field
        # assertions to the lambda block so a wrong-field copy cannot pass
        # on global string presence.
        enabled_block = self._sms_lambda_block("onSetSmsScreeningEnabled = {")
        self.assertIn("copy(enabled = enabled)", enabled_block)
        self.assertNotIn("rejectUnknown = rejectUnknown", enabled_block)
        reject_unknown_block = self._sms_lambda_block("onSetSmsScreeningRejectUnknown = {")
        self.assertIn("rejectUnknown = rejectUnknown", reject_unknown_block)
        self.assertNotIn("enabled = enabled", reject_unknown_block)
        reject_withheld_block = self._sms_lambda_block("onSetSmsScreeningRejectWithheld = {")
        self.assertIn("rejectWithheld = rejectWithheld", reject_withheld_block)
        self.assertNotIn("enabled = enabled", reject_withheld_block)
        # Saved-senders-only goes through the existing single-pref writer.
        saved_block = self._sms_lambda_block("onSetSmsSavedSendersOnly = {")
        self.assertIn("setSmsSavedSendersOnly(savedSendersOnly)", saved_block)
        self.assertNotIn("setSmsScreeningConfig", saved_block)
        # No fresh SMS config construction in UI code.
        for name, text in UI_FILES.items():
            with self.subTest(file=name):
                self.assertIsNone(
                    re.search(r"(?<![A-Za-z])SmsScreeningConfig\(", text), name)

    @staticmethod
    def _sms_lambda_block(marker):
        start = MAIN.index(marker)
        end = MAIN.index("\n            },", start)
        return MAIN[start:end]

    def test_no_fresh_screening_config_in_ui(self):
        # A fresh construction is "ScreeningConfig(" not preceded by the
        # "set" of setScreeningConfig( and not the lowercase property.
        for name, text in UI_FILES.items():
            with self.subTest(file=name):
                self.assertIsNone(
                    re.search(r"(?<![A-Za-z])ScreeningConfig\(", text), name)

    def test_policy_section_wiring(self):
        self.assertIn("ScreeningSettingsSection(", SHEET)
        self.assertIn("settings.screeningEnabled", SHEET)
        self.assertIn("settings.screeningActions.rejectsOnAllLines(CallRule.NOT_CONTACT)", SHEET)
        self.assertIn("settings.screeningActions.rejectsOnAllLines(CallRule.HIDDEN)", SHEET)
        self.assertIn("settings.screeningExplicitDeny", SHEET)
        self.assertIn("settings.screeningExplicitAllow", SHEET)
        self.assertIn("R.string.screening_disclaimer", SCREENING_UI)
        # Mutual exclusion in both directions; behaviour: ScreeningNumberKeyTest.
        self.assertIn(
            "return if (block) deny.without() + entry to allow.without() "
            "else deny.without() to allow.without() + entry", SCREENING_UI)
        # Foreign prefixes stay storage/logic-only: no field/access in UI code
        # (the word may appear in the section's explanatory comment only).
        self.assertNotIn("val foreignPrefixes", SCREENING_UI)
        self.assertNotIn(".foreignPrefixes", SCREENING_UI)
        self.assertNotIn("screeningForeignPrefixes", SHEET)

    def test_block_reason_reaches_history_without_call_log_access(self):
        repo = (SRC / "data/UnifiedCallLogRepository.kt").read_text()
        startDelim = "val (rawSipLogs, readError) = readLocalSipLogs()"
        endDelim = "val merged = if (sipLogs == null)"
        self.assertLess(repo.index(startDelim), repo.index(endDelim))
        rows = repo[repo.index(startDelim):repo.index(endDelim)]
        self.assertIn("val sipLogs = rawSipLogs", rows)
        self.assertIn("withBlockReasons(it, readScreenedCalls())", rows)

    def test_disclaimer_verbatim_in_base_values(self):
        strings = ET.parse(ROOT / "app/src/main/res/values/strings.xml").getroot()
        values = {s.get("name"): s.text for s in strings.findall("string")}
        self.assertEqual(DISCLAIMER, values["screening_disclaimer"])

    def test_manifest_unchanged_from_base(self):
        manifest = ROOT / "app/src/main/AndroidManifest.xml"
        base = subprocess.run(
            ["git", "rev-parse", "--verify", "--quiet", BASE + "^{commit}"],
            cwd=ROOT, capture_output=True)
        if base.returncode == 0:
            base_text = subprocess.run(
                ["git", "show", f"{BASE}:app/src/main/AndroidManifest.xml"],
                cwd=ROOT, capture_output=True, text=True).stdout
            # #19 slice 2 moved the UnifiedPush receiver/service and the
            # distributor REGISTER query to :feature-push-android; #643
            # owns InCallActivity's rotation attrs (configChanges added,
            # screenOrientation portrait -> fullUser); every other
            # manifest change since BASE is still a screening-guard failure.
            self.assertEqual(
                self._without_push(base_text),
                self._without_push(manifest.read_text()),
            )
        # Hermetic shape check independent of git history.
        root = ET.parse(manifest).getroot()
        screening = [
            s for s in root.iter("service")
            if s.get(ANDROID + "permission") == "android.permission.BIND_SCREENING_SERVICE"
        ]
        self.assertEqual(1, len(screening))
        service = screening[0]
        self.assertEqual("true", service.get(ANDROID + "exported"))
        actions = [a.get(ANDROID + "name")
                   for a in service.iter("action")]
        self.assertIn("android.telecom.CallScreeningService", actions)

    @staticmethod
    def _without_push(text):
        """Serialize a manifest with push-owned declarations and the #643
        InCallActivity rotation attrs (configChanges/screenOrientation) removed."""
        root = ET.fromstring(text)
        for app in root.findall("application"):
            # Main already has this private entry for held texts.
            for alias in app.findall("activity-alias"):
                if len(alias) == 0 and alias.attrib == {
                    ANDROID + "name": ".ui.HeldTextEntry",
                    ANDROID + "exported": "false",
                    ANDROID + "targetActivity": ".ui.MainActivity",
                }:
                    app.remove(alias)
            # Resolve the everyday placeholders only on the intended nodes.
            for node in [app, *app.findall("service")]:
                if node is app or node.get(ANDROID + "name") == ".telecom.ScreeningCallScreeningService":
                    if node.get(ANDROID + "label") == "${appLabel}":
                        node.set(ANDROID + "label", "@string/app_name")
            for tag in ("receiver", "service"):
                for node in list(app.findall(tag)):
                    name = node.get(ANDROID + "name") or ""
                    if ".push." in name or name.endswith(
                            ("UnifiedPushReceiver", "RaiseToForegroundService",
                             # #958 daily refresh of the user's spam lists.
                             "SpamListRefreshJob")) or name == ".service.NearWriteUpJobService":
                        app.remove(node)
            for activity in app.findall("activity"):
                if activity.get(ANDROID + "name") == ".ui.incall.InCallActivity":
                    if activity.get(ANDROID + "taskAffinity") == "${applicationId}.incall":
                        activity.set(ANDROID + "taskAffinity", "org.evensteven.phone.incall")
                    # #643 owns in-call rotation: orientation/configChanges.
                    for attr in ("configChanges", "screenOrientation"):
                        activity.attrib.pop(ANDROID + attr, None)
        for queries in root.findall("queries"):
            for intent in list(queries.findall("intent")):
                if any(
                    a.get(ANDROID + "name")
                    == "org.unifiedpush.android.distributor.REGISTER"
                    for a in intent.findall("action")
                ):
                    queries.remove(intent)
        # #1299 merge: carrier SIM texting joined the normal app, so its
        # role-eligible permissions and sms.* components moved into this
        # manifest; the screening guard keeps ignoring exactly that surface.
        for node in list(root):
            if node.tag == "uses-permission":
                short = (node.get(ANDROID + "name") or "").rsplit(".", 1)[-1]
                if short in ("RECEIVE_SMS", "READ_SMS", "SEND_SMS",
                             "RECEIVE_MMS", "RECEIVE_WAP_PUSH"):
                    root.remove(node)
        for app in root.findall("application"):
            for tag in ("receiver", "service", "activity", "provider"):
                for node in list(app.findall(tag)):
                    name = node.get(ANDROID + "name") or ""
                    if name.startswith("org.evensteven.phone.sms."):
                        app.remove(node)
                    if tag == "provider" and "mmspdu" in (
                            node.get(ANDROID + "authorities") or ""):
                        app.remove(node)
        for node in root.iter():
            if node.text is not None and not node.text.strip():
                node.text = None
            if node.tail is not None and not node.tail.strip():
                node.tail = None
        return ET.tostring(root)


if __name__ == "__main__":
    unittest.main()
