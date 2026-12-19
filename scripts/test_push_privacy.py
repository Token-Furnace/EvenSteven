"""Source checks for sensitive values previously copied into push diagnostics."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
FEATURE_PUSH = ROOT / "feature-push/src/main/kotlin/org/evensteven/phone/push"
PUSH_ANDROID = ROOT / "feature-push-android/src/main/java/org/evensteven/phone/push"

CLIENT = FEATURE_PUSH / "DirectNtfyClient.kt"
CONTRACTS = FEATURE_PUSH / "PushContracts.kt"
SESSION = FEATURE_PUSH / "PushSession.kt"
MANAGER = PUSH_ANDROID / "PushNotificationManager.kt"


class PushPrivacy(unittest.TestCase):
    def test_wake_callbacks_only_signal_arrival(self):
        client = CLIENT.read_text()
        self.assertIn("onWake: () -> Unit", client)
        self.assertIn("onWake()", client)

        contracts = CONTRACTS.read_text()
        self.assertIn("fun onWakeSip()", contracts)
        self.assertIn("fun startSipService()", contracts)

        session = SESSION.read_text()
        self.assertIn("wakeCallbacks.onWakeSip()", session)
        self.assertIn("wakeCallbacks.startSipService()", session)

    def test_push_logs_never_interpolate_message_content(self):
        for path in (CLIENT, SESSION, MANAGER):
            for line in path.read_text().splitlines():
                if "logSink(" in line or ".log(" in line:
                    with self.subTest(path=path.name, line=line):
                        self.assertNotRegex(
                            line,
                            r"payload|caller|reason|sseUrl|preview|dist\b",
                        )

    def test_no_payload_previews(self):
        for path in (SESSION, MANAGER):
            with self.subTest(path=path.name):
                self.assertNotRegex(
                    path.read_text(),
                    r"callerName|callerNumber|payloadPreview|statusDetail = reason",
                )
        client = CLIENT.read_text()
        self.assertNotRegex(client, r't\.message|optString\("(message|title)"')


if __name__ == "__main__":
    unittest.main()
