"""Pin docs/FOREGROUND-SERVICE-TYPES.md to the real FGS call sites (issue #2)."""

import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DOC = ROOT / "docs" / "FOREGROUND-SERVICE-TYPES.md"
MANIFEST = ROOT / "app/src/main/AndroidManifest.xml"
SERVICE_KT = (
    ROOT
    / "app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt"
)
POLICY_KT = (
    ROOT
    / "app/src/main/java/org/evensteven/phone/service/FgsTypePolicy.kt"
)
BOOT_KT = ROOT / "app/src/main/java/org/evensteven/phone/service/BootReceiver.kt"
COORDINATOR_KT = (
    ROOT
    / "app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"
)
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

MANIFEST_TOKEN_TO_CONSTANT = {
    "phoneCall": "FOREGROUND_SERVICE_TYPE_PHONE_CALL",
    "dataSync": "FOREGROUND_SERVICE_TYPE_DATA_SYNC",
    "camera": "FOREGROUND_SERVICE_TYPE_CAMERA",
    "microphone": "FOREGROUND_SERVICE_TYPE_MICROPHONE",
    "specialUse": "FOREGROUND_SERVICE_TYPE_SPECIAL_USE",
    "location": "FOREGROUND_SERVICE_TYPE_LOCATION",
    "connectedDevice": "FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE",
    "mediaPlayback": "FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK",
    "mediaProjection": "FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION",
    "health": "FOREGROUND_SERVICE_TYPE_HEALTH",
    "remoteMessaging": "FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING",
    "systemExempted": "FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED",
    "shortService": "FOREGROUND_SERVICE_TYPE_SHORT_SERVICE",
}

ENTRY_POINTS = (
    "onCreate",
    "showOngoingCallNotification",
    "showIncomingCallNotification",
    "clearCallNotification",
    "onDestroy",
    "onTaskRemoved",
    "start",
)


class FgsTypeDocs(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.doc = DOC.read_text(encoding="utf-8")
        cls.kt = SERVICE_KT.read_text(encoding="utf-8")
        cls.policy_kt = POLICY_KT.read_text(encoding="utf-8")

    def test_every_type_constant_in_code_is_documented(self):
        tokens = set(re.findall(r"FOREGROUND_SERVICE_TYPE_[A-Z_]+", self.kt))
        tokens |= set(
            re.findall(r"FOREGROUND_SERVICE_TYPE_[A-Z_]+", self.policy_kt)
        )
        self.assertTrue(tokens)
        for token in sorted(tokens):
            self.assertIn(token, self.doc)

    def test_every_declared_manifest_type_is_documented(self):
        declared = set()
        for svc in ET.parse(MANIFEST).getroot().iter("service"):
            raw = svc.attrib.get(f"{ANDROID_NS}foregroundServiceType", "")
            declared.update(t.strip() for t in raw.split("|") if t.strip())
        self.assertTrue(declared)
        for token in sorted(declared):
            constant = MANIFEST_TOKEN_TO_CONSTANT.get(token, token)
            self.assertIn(constant, self.doc)

    def test_every_documented_entry_point_exists_in_code(self):
        for name in ENTRY_POINTS:
            self.assertIn(name, self.doc)
            self.assertRegex(self.kt, rf"fun {name}\b")

    def test_zero_type_sites_point_at_the_checker_allowlist(self):
        self.assertIn("ZERO_TYPE_ALLOWLIST", self.doc)
        self.assertIn("check_foreground_service_types.py", self.doc)
        # The microphone type is documented: calls only, with RECORD_AUDIO.
        self.assertIn("FOREGROUND_SERVICE_TYPE_MICROPHONE", self.doc)

    def test_no_failure_driven_silent_type_switching(self):
        # Issue #2: no failure-driven mask switching anywhere — the pure
        # policy decides every mask upfront. specialUse is the idle
        # mask (not on Android 15+'s BOOT_COMPLETED-restricted list; no
        # documented exemption or time limit found on the Android pages
        # checked);
        # it must never appear in the service (no retry-with-different-type
        # path) and only in the policy's idle branches.
        self.assertNotIn("FOREGROUND_SERVICE_TYPE_SPECIAL_USE", self.kt)
        for source in (self.kt, self.policy_kt):
            self.assertNotIn("retrying with specialUse", source)
            self.assertNotIn("retrying phoneCall-only", source)
        self.assertRegex(
            self.policy_kt,
            r"REGISTRATION_IDLE ->\s*ServiceInfo\.FOREGROUND_SERVICE_TYPE_SPECIAL_USE",
        )
        for state in ("ACTIVE_AUDIO", "ACTIVE_VIDEO"):
            self.assertNotRegex(
                self.policy_kt,
                state + r" ->[^}]*FOREGROUND_SERVICE_TYPE_SPECIAL_USE",
            )
        self.assertIn("FgsTypePolicy.stateMask", self.kt)
        self.assertIn("fgs_start_failed state=", self.kt)
        self.assertIn("fgs_type state=", self.kt)
        self.assertIn("camera_type_not_asserted", self.kt)
        self.assertIn("activeFgsType", self.kt)
        self.assertIn("lastFgsFailure", self.kt)
        self.assertNotIn("FOREGROUND_SERVICE_TYPE_MICROPHONE", self.kt)
        # The policy adds the microphone type to active calls only.
        for state in ("REGISTRATION_IDLE", "TEARDOWN_RESTORE"):
            self.assertRegex(
                self.policy_kt,
                state + r" ->\s*ServiceInfo\.FOREGROUND_SERVICE_TYPE_SPECIAL_USE\n",
            )
        self.assertIn("microphone_type_refused", self.kt)
        self.assertIn("microphone_type_refused", self.doc)

    def test_start_returns_boolean_and_callers_log_denied(self):
        self.assertIn("fun start(context: Context): Boolean", self.kt)
        boot = BOOT_KT.read_text(encoding="utf-8")
        self.assertIn("fgs_start_denied state=boot", boot)
        coordinator = COORDINATOR_KT.read_text(encoding="utf-8")
        self.assertIn("fgs_start_denied state=incoming", coordinator)

    def test_failure_semantics_documented(self):
        for token in (
            "FgsTypePolicy",
            "fgs_start_failed",
            "fgs_type",
            "camera_type_not_asserted",
            "activeFgsType",
            "lastFgsFailure",
            "fgs_start_denied",
        ):
            self.assertIn(token, self.doc)


if __name__ == "__main__":
    unittest.main()
