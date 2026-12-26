"""Foreground-service type guardrails. Silent fallbacks in SipForegroundService must stay logged."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app"
SRC = APP / "src/main/java/org/evensteven/phone"
SERVICE_KT = SRC / "service/SipForegroundService.kt"
POLICY_KT = SRC / "service/FgsTypePolicy.kt"
BOOT_KT = SRC / "service/BootReceiver.kt"
COORDINATOR_KT = SRC / "service/UnifiedCallCoordinator.kt"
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
        # Issue #2: the type tokens now live in the pure FgsTypePolicy;
        # SipForegroundService only consumes FgsTypePolicy.stateMask.
        tokens = set(re.findall(r"FOREGROUND_SERVICE_TYPE_[A-Z_]+", SERVICE_KT.read_text()))
        tokens |= set(re.findall(r"FOREGROUND_SERVICE_TYPE_[A-Z_]+", POLICY_KT.read_text()))
        self.assertTrue(tokens, "no FOREGROUND_SERVICE_TYPE_* tokens in service/policy sources")
        runtime = set()
        for token in tokens:
            self.assertIn(token, TYPE_TOKENS, f"unmapped token {token}: add its manifest type")
            runtime.add(TYPE_TOKENS[token])
        self.assertTrue(runtime.issubset(declared),
                        f"runtime types {sorted(runtime - declared)} not declared; "
                        f"declared={sorted(declared)}")

    def test_timeout_and_refused_start_tell_the_user(self):
        kt = SERVICE_KT.read_text()
        block = kt.split("override fun onTimeout(startId: Int, fgsType: Int)", 1)[1].split("override fun", 1)[0]
        self.assertIn("IncomingUnavailableNotice.Reason.TIME_LIMIT", block)
        self.assertIn("stopSelf()", block)
        block = kt.split("private fun scheduleFgsRetry", 1)[1].split("private fun continueAfterForeground", 1)[0]
        self.assertIn("IncomingUnavailableNotice.Reason.START_BLOCKED", block)
        block = kt.split("fun start(context: Context): Boolean", 1)[1].split("fun updateStatusNotification", 1)[0]
        self.assertIn("IncomingUnavailableNotice.Reason.START_BLOCKED", block)

    def test_logging_sites_and_no_retry(self):
        kt = SERVICE_KT.read_text()
        # 1. start() returns Boolean and logs a denied dispatch itself.
        block = kt.split("fun start(context: Context): Boolean", 1)[1].split("fun updateStatusNotification", 1)[0]
        self.assertIn("Log.w(TAG,", block)
        self.assertIn("fgs_start_denied state=service_start", block)
        self.assertIn("result.isSuccess", block)
        # 2. onCreate: intended-mask failure is recorded, then retried with
        # the SAME mask (issue #2 coldboot ladder) — never a mask switch.
        block = kt.split("override fun onCreate()", 1)[1].split("private fun continueAfterForeground()", 1)[0]
        self.assertIn("FgsTypePolicy.stateMask(FgsTypePolicy.State.REGISTRATION_IDLE", block)
        self.assertIn("recordFgsFailure(this, FgsTypePolicy.State.REGISTRATION_IDLE", block)
        self.assertNotIn("SPECIAL_USE", block)
        self.assertNotIn("retrying with", block)
        # 3. Retries exhausted: still stops itself, but loudly and only then.
        self.assertIn("scheduleFgsRetry", kt)
        self.assertIn("startForeground failed after retries, stopping self", kt)
        self.assertIn("stopSelf()", kt.split("scheduleFgsRetry", 1)[1].split("private fun continueAfterForeground", 1)[0])
        # 4. Ongoing call: intended-mask failure is recorded, never a retry
        # with a substitute type beyond the refused bit; a missing camera
        # permission is only logged.
        # Only the microphone or camera bit may be dropped, on a type
        # refusal (SecurityException, or on API 36
        # ForegroundServiceStartNotAllowedException — issue #2), and that
        # is logged (Android 14+ refuses both to an app off screen).
        ongoing = kt.split("fun showOngoingCallNotification", 1)[1]
        block = ongoing.split("val service = activeInstance", 1)[1].split("val fallback", 1)[0]
        self.assertIn("FgsTypePolicy.stateMask(fgsState", block)
        self.assertIn("camera_type_not_asserted", block)
        self.assertEqual(
            block.count("FgsTypePolicy.isStartRefused(attempt.exceptionOrNull()?.javaClass?.simpleName)"), 2
        )
        self.assertIn("FgsTypePolicy.hasMicrophone(fgsType)", block)
        self.assertIn("microphone_type_refused state=", block)
        self.assertIn("FgsTypePolicy.hasCamera(fgsType)", block)
        self.assertIn("camera_type_refused state=", block)
        self.assertEqual(block.count("service.startForeground("), 3)
        # A running microphone or camera type is never given up by a later update.
        self.assertIn("if (FgsTypePolicy.hasMicrophone(service.activeFgsType))", block)
        self.assertIn("if (FgsTypePolicy.hasCamera(service.activeFgsType))", block)
        self.assertIn("recordFgsFailure(service, fgsState", block)
        self.assertNotIn("retrying", block)
        # 5. No activeInstance: plain-notification downgrade in showOngoingCallNotification.
        self.assertIn("Log.w(TAG,", block)
        self.assertIn("activeInstance is null, using plain notification fallback", block)
        # Successful transitions are recorded + logged exactly once per site.
        self.assertIn("fgs_type state=$state mask=$mask", kt)
        self.assertIn("fgs_start_failed state=$state mask=$mask cause=$cause", kt)
        self.assertIn("activeFgsType", kt)
        self.assertIn("lastFgsFailure", kt)
        # Boot / incoming-SIP callers log a denied start (issue #2).
        self.assertIn("fgs_start_denied state=boot", BOOT_KT.read_text())
        self.assertIn("fgs_start_denied state=incoming", COORDINATOR_KT.read_text())


if __name__ == "__main__":
    unittest.main()
