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
    def __init__(self, crash_for=(), qemu="1", pids=("42",), shown=DISPLAYED,
                 resumed=None, resumed_states=()):
        self.crash_for, self.qemu, self.pids, self.shown = crash_for, qemu, list(pids), shown
        self.resumed = resumed or "mResumedActivity: ActivityRecord{u0 org.evensteven.phone/.ui.MainActivity}"
        self.resumed_states = list(resumed_states)
        self.installed, self.calls = None, []

    def __call__(self, *args, check=True, timeout=0):
        self.calls.append(args)
        cmd = " ".join(args)
        if args[0] == "install":
            self.installed = ("update:" if "-r" in args else "fresh:") + args[-1]
        if "qemu" in cmd:
            return self.qemu
        if "resolve-activity" in cmd:
            package = "org.evensteven.phone.alpha" if "org.evensteven.phone.alpha" in cmd else "org.evensteven.phone"
            return f"priority=0\n{package}/.ui.MainActivity"
        if "dumpsys activity activities" in cmd:
            if len(self.resumed_states) > 1:
                return self.resumed_states.pop(0)
            if self.resumed_states:
                return self.resumed_states[0]
            return self.resumed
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
        fake = FakeAdb()
        rc, out = self.run_smoke(fake, "--baseline", "old.apk")
        self.assertEqual(0, rc)
        self.assertEqual(2, out.count("PASS"))
        self.assertNotIn("-g", [arg for call in fake.calls for arg in call])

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

    def test_alpha_requires_resumed_app_and_completes_25_second_watch(self):
        alpha = "org.evensteven.phone.alpha"
        fake = FakeAdb(
            resumed=f"mResumedActivity: ActivityRecord{{u0 {alpha}/.ui.MainActivity}}",
            shown=f"Displayed {alpha}/.ui.MainActivity")
        rc, out = self.run_smoke(fake, "--everyday", "--watch", "25")
        self.assertEqual(0, rc)
        self.assertIn("PASS fresh install + launch", out)
        self.assertIn(("install", "-g", "new.apk"), fake.calls)
        self.assertGreaterEqual(sum("dumpsys activity activities" in " ".join(c) for c in fake.calls), 25)

    def test_alpha_does_not_count_permission_dialog_as_app_displayed(self):
        alpha = "org.evensteven.phone.alpha"
        controller = "mResumedActivity: ActivityRecord{u0 com.android.permissioncontroller/.GrantPermissionsActivity}"
        foreground = f"mResumedActivity: ActivityRecord{{u0 {alpha}/.ui.MainActivity}}"
        fake = FakeAdb(
            shown=f"Displayed {alpha}/.ui.MainActivity",
            resumed_states=[controller, foreground])
        rc, out = self.run_smoke(fake, "--everyday", "--watch", "25")
        self.assertEqual(0, rc)
        self.assertIn("PASS fresh install + launch", out)

    def test_alpha_fails_when_unrelated_activity_takes_foreground(self):
        alpha = "mResumedActivity: ActivityRecord{u0 org.evensteven.phone.alpha/.ui.MainActivity}"
        home = "mResumedActivity: ActivityRecord{u0 com.android.launcher3/.Launcher}"
        fake = FakeAdb(
            shown="Displayed org.evensteven.phone.alpha/.ui.MainActivity",
            resumed_states=[alpha, home])
        rc, out = self.run_smoke(fake, "--everyday", "--watch", "25")
        self.assertEqual(1, rc)
        self.assertIn("test app left foreground", out)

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
