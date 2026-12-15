"""Source checks for sensitive values previously copied into push diagnostics."""
from pathlib import Path
import unittest

PUSH = Path(__file__).resolve().parents[1] / "app/src/main/java/org/evensteven/phone/push"


class PushPrivacy(unittest.TestCase):
    def test_wake_callbacks_only_signal_arrival(self):
        for name, callback in [("DirectNtfyClient", "onWake"), ("PushNotificationManager", "onWakeSip")]:
            source = (PUSH / f"{name}.kt").read_text()
            with self.subTest(callback=callback):
                self.assertIn(f"{callback}: () -> Unit", source)
                self.assertIn(f"{callback}()", source)

    def test_push_logs_never_interpolate_message_content(self):
        for name in ["DirectNtfyClient", "PushNotificationManager"]:
            source = (PUSH / f"{name}.kt").read_text()
            for line in source.splitlines():
                if "logSink(" in line:
                    with self.subTest(name=name, line=line):
                        self.assertNotRegex(line, r"payload|caller|reason|sseUrl|preview|dist\b")

    def test_no_payload_previews(self):
        manager = (PUSH / "PushNotificationManager.kt").read_text()
        self.assertNotRegex(manager, r"callerName|callerNumber|payloadPreview|statusDetail = reason")
        client = (PUSH / "DirectNtfyClient.kt").read_text()
        self.assertNotRegex(client, r't\.message|optString\("(message|title)"')
