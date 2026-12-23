"""launch_smoke.py verdicts against a scripted adb (no device)."""
import contextlib
import io
import sys
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).parent))
import launch_smoke as ls  # noqa: E402

JAVA = "E AndroidRuntime: Process: org.evensteven.phone, PID: 42"
DISPLAYED = "Displayed org.evensteven.phone/.ui.MainActivity"


class FakeAdb:
    def __init__(self, crash_for=(), qemu="1", pids=("42",), shown=DISPLAYED):
        self.crash_for, self.qemu, self.pids, self.shown = crash_for, qemu, list(pids), shown
        self.installed, self.calls = None, []

    def __call__(self, *args, check=True, timeout=0):
        self.calls.append(args)
        cmd = " ".join(args)
        if args[0] == "install":
            self.installed = ("update:" if "-r" in args else "fresh:") + args[-1]
        if "qemu" in cmd:
            return self.qemu
        if "resolve-activity" in cmd:
            return "priority=0\norg.evensteven.phone/.ui.MainActivity"
        if "-b crash" in cmd:
            return JAVA if self.installed in self.crash_for else ""
        if "pidof" in cmd:
            return self.pids.pop(0) if len(self.pids) > 1 else self.pids[0]
        if "ActivityTaskManager:I" in cmd and self.shown:
            return "I ActivityTaskManager: " + self.shown
        return ""


class LaunchSmokeTest(unittest.TestCase):
    def run_smoke(self, fake, *args):
        clock = iter(range(100000))
        out = io.StringIO()
        with mock.patch.object(ls, "adb", fake), \
                mock.patch.object(ls.time, "sleep"), \
                mock.patch.object(ls.time, "monotonic", lambda: next(clock)), \
                contextlib.redirect_stdout(out):
            return ls.main(["new.apk", *args]), out.getvalue()

    def test_healthy_fresh_and_update(self):
        rc, out = self.run_smoke(FakeAdb(), "--baseline", "old.apk")
        self.assertEqual(0, rc)
        self.assertEqual(2, out.count("PASS"))

    def test_fresh_crash_fails(self):
        rc, out = self.run_smoke(FakeAdb(crash_for=["fresh:new.apk"]))
        self.assertEqual(1, rc)
        self.assertIn("FAIL fresh install", out)

    def test_update_crash_fails(self):
        rc, out = self.run_smoke(FakeAdb(crash_for=["update:new.apk"]), "--baseline", "old.apk")
        self.assertEqual(1, rc)
        self.assertIn("FAIL update over baseline", out)

    def test_broken_baseline_only_warns(self):
        rc, out = self.run_smoke(FakeAdb(crash_for=["fresh:old.apk"]), "--baseline", "old.apk")
        self.assertEqual(0, rc)
        self.assertIn("::warning::", out)

    def test_silent_restart_fails(self):
        rc, out = self.run_smoke(FakeAdb(pids=["42", "43"]))
        self.assertEqual(1, rc)
        self.assertIn("died or restarted", out)

    def test_never_shown_fails(self):
        rc, out = self.run_smoke(FakeAdb(shown=""))
        self.assertEqual(1, rc)
        self.assertIn("no first frame", out)

    def test_permission_question_over_first_frame_passes(self):
        asked = "START u0 {act=android.content.pm.action.REQUEST_PERMISSIONS} from uid 10190"
        self.assertEqual(0, self.run_smoke(FakeAdb(shown=asked))[0])

    def test_app_process_never_started_fails(self):
        self.assertEqual(1, self.run_smoke(FakeAdb(pids=[""]))[0])

    def test_refuses_real_device(self):
        fake = FakeAdb(qemu="")
        self.assertEqual(1, self.run_smoke(fake)[0])
        self.assertFalse([c for c in fake.calls if c[0] in ("install", "uninstall")])

    def test_crash_matching(self):
        self.assertTrue(ls.crashes(JAVA))
        self.assertTrue(ls.crashes("pid: 1, name: x  >>> org.evensteven.phone <<<"))
        self.assertTrue(ls.crashes("Process: org.evensteven.phone:eventlog, PID: 7"))
        self.assertFalse(ls.crashes("Process: org.evensteven.phone.smsroleproof, PID: 7"))
        self.assertFalse(ls.crashes("Process: com.android.systemui, PID: 7"))


if __name__ == "__main__":
    unittest.main()
