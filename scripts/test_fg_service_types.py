"""Foreground-service type guardrails. Silent fallbacks in SipForegroundService must stay logged."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app"
SRC = APP / "src/main/java/org/evensteven/phone"
SERVICE_KT = SRC / "service/SipForegroundService.kt"
ANDROID = '{http://schemas.android.com/apk/res/android}'

TYPE_TOKENS = {
    "FOREGROUND_SERVICE_TYPE_CAMERA": "camera",
    "FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE": "connectedDevice",
    "FOREGROUND_SERVICE_TYPE_DATA_SYNC": "dataSync",
    "FOREGROUND_SERVICE_TYPE_HEALTH": "health",
    "FOREGROUND_SERVICE_TYPE_LOCATION": "location",
    "FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK": "mediaPlayback",
    "FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION": "mediaProjection",
    "FOREGROUND_SERVICE_TYPE_MICROPHONE": "microphone",
    "FOREGROUND_SERVICE_TYPE_NONE": "none",
    "FOREGROUND_SERVICE_TYPE_PHONE_CALL": "phoneCall",
    "FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING": "remoteMessaging",
    "FOREGROUND_SERVICE_TYPE_SHORT_SERVICE": "shortService",
    "FOREGROUND_SERVICE_TYPE_SPECIAL_USE": "specialUse",
    "FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED": "systemExempted",
}


class ForegroundServiceTypes(unittest.TestCase):
    def test_runtime_types_subset_of_declared(self):
        manifest = ET.parse(APP / "src/main/AndroidManifest.xml")
        declared = None
        for service in manifest.getroot().iter("service"):
            if service.attrib.get(ANDROID + "name", "").endswith("SipForegroundService"):
                raw = service.attrib.get(ANDROID + "foregroundServiceType", "")
                declared = {t.strip() for t in raw.split("|") if t.strip()}
        self.assertIsNotNone(declared, "SipForegroundService service not found in manifest")
        self.assertTrue(declared, "SipForegroundService declares no foregroundServiceType")
        tokens = set(re.findall(r"FOREGROUND_SERVICE_TYPE_[A-Z_]+", SERVICE_KT.read_text()))
        self.assertTrue(tokens, "no FOREGROUND_SERVICE_TYPE_* tokens in SipForegroundService.kt")
        runtime = set()
        for token in tokens:
            self.assertIn(token, TYPE_TOKENS, f"unmapped token {token}: add its manifest type")
            runtime.add(TYPE_TOKENS[token])
        self.assertTrue(runtime.issubset(declared),
                        f"runtime types {sorted(runtime - declared)} not declared; "
                        f"declared={sorted(declared)}")

    def test_five_logging_sites(self):
        kt = SERVICE_KT.read_text()
        # 1. start() runCatching failure.
        block = kt.split("fun start(context: Context)", 1)[1].split("fun updateStatusNotification", 1)[0]
        self.assertIn("Log.w(TAG,", block)
        self.assertIn("start: startForegroundService failed", block)
        # 2. Idle phoneCall failure falling back to dataSync in onCreate.
        block = kt.split("override fun onCreate()", 1)[1].split("if (!started)", 1)[0]
        self.assertIn("Log.w(TAG,", block)
        self.assertIn("onCreate: phoneCall startForeground failed, retrying with dataSync", block)
        # 3. Double failure still stops itself, but loudly.
        block = kt.split("if (!started)", 1)[1].split("acquireWifiLock()", 1)[0]
        self.assertIn("Log.e(TAG,", block)
        self.assertIn("onCreate: startForeground failed, stopping self", block)
        self.assertIn("stopSelf()", block)
        # 4. Camera-mask failure retrying phoneCall-only.
        block = kt.split("if (attempt.isFailure", 1)[1].split("if (attempt.isSuccess) return", 1)[0]
        self.assertIn("Log.w(TAG,", block)
        self.assertIn("retrying phoneCall-only", block)
        # 5. No activeInstance: plain-notification downgrade in showOngoingCallNotification.
        ongoing = kt.split("fun showOngoingCallNotification", 1)[1]
        block = ongoing.split("val service = activeInstance", 1)[1].split("val fallback", 1)[0]
        self.assertIn("Log.w(TAG,", block)
        self.assertIn("activeInstance is null, using plain notification fallback", block)


if __name__ == "__main__":
    unittest.main()
