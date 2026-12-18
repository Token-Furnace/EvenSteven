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
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

MANIFEST_TOKEN_TO_CONSTANT = {
    "phoneCall": "FOREGROUND_SERVICE_TYPE_PHONE_CALL",
    "dataSync": "FOREGROUND_SERVICE_TYPE_DATA_SYNC",
    "camera": "FOREGROUND_SERVICE_TYPE_CAMERA",
    "microphone": "FOREGROUND_SERVICE_TYPE_MICROPHONE",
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

    def test_every_type_constant_in_code_is_documented(self):
        tokens = set(re.findall(r"FOREGROUND_SERVICE_TYPE_[A-Z_]+", self.kt))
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
        # The microphone type is documented as intentionally unused.
        self.assertIn("FOREGROUND_SERVICE_TYPE_MICROPHONE", self.doc)


if __name__ == "__main__":
    unittest.main()
