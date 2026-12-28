#!/usr/bin/env python3
"""Install the built APK on an emulator, open it, and fail if it crashes.

1. Fresh install (no old data), launch.
2. With --baseline: fresh install of the older build, launch, update to the
   candidate keeping data, launch.

Both APKs must carry the same signature. DESTRUCTIVE: uninstalls the app, so
it refuses real devices. Uses the only attached device, or $ANDROID_SERIAL.
"""
import argparse
import subprocess
import sys
import time

PACKAGE = "org.evensteven.phone"
CRASH_LINES = 60


class SmokeError(Exception):
    pass


def adb(*args, check=True, timeout=240):
    try:
        r = subprocess.run(["adb", *args], capture_output=True, text=True,
                           errors="replace", timeout=timeout)
    except subprocess.TimeoutExpired:
        raise SmokeError(f"adb {' '.join(args)} timed out after {timeout}s") from None
    out = (r.stdout + r.stderr).strip()
    if check and r.returncode:
        raise SmokeError(f"adb {' '.join(args)} failed: {out}")
    return out


def shell(cmd, **kw):
    return adb("shell", cmd, **kw)


def crashes(log, package=PACKAGE):
    """True when a crash buffer names our package (Java or native crash)."""
    for line in log.splitlines():
        for mark in (f"Process: {package}", f">>> {package}"):
            _, found, rest = line.partition(mark)
            # ":" is one of our own secondary processes; "." is another app.
            if found and rest[:1] in ("", ",", " ", ":"):
                return True
    return False


def install(apk, update=False):
    if not update:
        adb("uninstall", PACKAGE, check=False)
        if f"package:{PACKAGE}" in shell(f"pm list packages {PACKAGE}").split():
            raise SmokeError("old install is still there: not a fresh install")
    # Alpha runs only on an isolated emulator; pregrant its runtime requests so
    # the smoke judges app activity instead of a system permission dialog.
    options = ["-r"] if update else []
    if PACKAGE.endswith(".alpha"):
        options.append("-g")
    adb("install", *options, apk)


def screen_state():
    """What is on screen instead of the app, for the failure report."""
    return "\n".join([
        shell("dumpsys activity activities | grep -E 'ResumedActivity|mCurrentFocus'", check=False),
        shell("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", check=False),
        *adb("logcat", "-d", "-s", "ActivityTaskManager", "ActivityManager",
             "AndroidRuntime", check=False).splitlines()[-CRASH_LINES:]])


def launch(watch, start_timeout=90):
    """Open the app from its launcher icon and watch it for `watch` seconds."""
    shell(f"am force-stop {PACKAGE}")
    adb("logcat", "-b", "all", "-c")
    component = shell("cmd package resolve-activity --brief -a android.intent.action.MAIN "
                      f"-c android.intent.category.LAUNCHER {PACKAGE}").splitlines()[-1]
    if not component.startswith(PACKAGE + "/"):
        raise SmokeError(f"no launcher activity: {component}")
    # NEW_TASK | CLEAR_TASK: a permission dialog left from the previous launch
    # outlives force-stop, and a plain start would only bring that dialog back
    # without ever starting the app.
    out = shell(f"am start -f 0x10008000 -n {component}")
    if "Error" in out:
        raise SmokeError(f"am start: {out}")

    pid, shown_at, start = None, None, time.monotonic()
    deadline = start + start_timeout + watch
    while True:
        crash_log = adb("logcat", "-b", "crash", "-d")
        if crashes(crash_log, PACKAGE):
            raise SmokeError("app crashed:\n" + "\n".join(crash_log.splitlines()[:CRASH_LINES]))
        now_pid = shell(f"pidof {PACKAGE}", check=False)
        if pid and now_pid != pid:
            raise SmokeError(f"app process died or restarted (pid {pid} -> {now_pid or 'none'})")
        pid = now_pid or pid
        now = time.monotonic()
        if shown_at is None:
            log = adb("logcat", "-d", "-s", "ActivityTaskManager:I")
            if PACKAGE.endswith(".alpha"):
                state = shell("dumpsys activity activities")
                resumed = any(PACKAGE + "/" in line and "ResumedActivity" in line
                              for line in state.splitlines())
                if pid and f"Displayed {PACKAGE}/" in log and resumed:
                    shown_at = now
            elif pid and (f"Displayed {PACKAGE}/" in log or "action.REQUEST_PERMISSIONS" in log):
                shown_at = now
            if shown_at is None and now - start > start_timeout:
                subject = "resumed app" if PACKAGE.endswith(".alpha") else "first frame"
                raise SmokeError(f"no {subject} within {start_timeout}s (pid {pid})\n{screen_state()}")
        elif PACKAGE.endswith(".alpha"):
            state = shell("dumpsys activity activities")
            if not any(PACKAGE + "/" in line and "ResumedActivity" in line
                       for line in state.splitlines()):
                raise SmokeError("test app left foreground during watch")
            if now - shown_at >= watch:
                return
        elif now - shown_at >= watch:
            return
        if now > deadline:
            raise SmokeError(f"total launch watch exceeded {start_timeout + watch}s")
        time.sleep(1)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    global PACKAGE
    p.add_argument("apk")
    p.add_argument("--everyday", action="store_true", help="test the separate Alpha package")
    p.add_argument("--baseline", help="older APK, same signature: also test the update")
    p.add_argument("--watch", type=int, default=15, help="seconds to stay up after the first frame")
    a = p.parse_args(argv)
    PACKAGE = "org.evensteven.phone.alpha" if a.everyday else "org.evensteven.phone"
    step = "check device"
    try:
        if shell("getprop ro.kernel.qemu") != "1" and shell("getprop ro.boot.qemu") != "1":
            raise SmokeError("not an emulator; this test uninstalls the app")
        step = "fresh install + launch"
        install(a.apk)
        launch(a.watch)
        print(f"PASS {step}")
        if a.baseline:
            step = "install baseline"
            install(a.baseline)
            try:
                launch(a.watch)
            except SmokeError as e:
                # A broken baseline is not this change's fault, and must not
                # block the PR that repairs it.
                print(f"::warning::baseline does not launch cleanly: {str(e).splitlines()[0]}")
            step = "update over baseline + launch"
            install(a.apk, update=True)
            launch(a.watch)
            print(f"PASS {step}")
    except SmokeError as e:
        print(f"::error::Launch smoke failed: {step}")
        print(f"FAIL {step}: {e}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
