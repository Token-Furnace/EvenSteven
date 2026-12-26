#!/usr/bin/env python3
"""#844 per-account ring proof on an emulator with the debug (lab) APK.

What it proves, end to end on one emulator:
  A silent        -> ring_decision mode=SILENT, no tone started, no vibration
  B default       -> ring_decision starts the system default tone
  B custom tone   -> the picked file is the tone that starts
  B missing file  -> falls back to the system default (never silence)
  A vibrate-only  -> no tone for A (the negative case)
  A stays silent  -> B ringing never changes A (per-account isolation)

How the call arrives without a second handset or the PBX: two dummy SIP
accounts are staged through the debug SIP fixture (files/dev_sip_fixture.json)
pointing at a local SIP/TCP registrar reached through
`adb reverse tcp:PORT tcp:PORT`. The registrar (sip_lab_registrar.py) sends a
real incoming INVITE to one account at a time; the driver reads the app's own
`EvenStevenRing` logcat lines and cancels each call. No credentials, no TLS,
no external network.

The APK is never installed here: the signer rules keep installs on the deploy
command. Pass --apk only to check that the emulator already runs that exact
build (sha256 of the installed base APK).

Usage:
  SERIAL=emulator-5598 scripts/lab-proof/ring-proof.sh [--apk FILE] [--port N]
       [--timeout S] [--keep]

Exit: 0 all checks pass, 1 a check failed, 2 setup/precondition failed.
Every check prints one greppable PASS/FAIL line; the last line is
`RING PROOF: PASS|FAIL n/m`.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from sip_lab_registrar import SipLabRegistrar  # noqa: E402

PKG = "org.evensteven.phone"
RING_TAG = "EvenStevenRing"
LAB_RING_TAG = "EvenStevenLabRing"

ADB = os.environ.get("ADB", "adb")
SERIAL = ""
PORT = 15060
TRANSPORT = "udp"
SIP_HOST = "10.0.2.2"
FORWARDS: set[int] = set()
CHOICE_PORT: int | None = None


class SetupError(Exception):
    pass


class Results:
    def __init__(self) -> None:
        self.rows: list[tuple[bool, str, str]] = []

    def add(self, ok: bool, name: str, detail: str = "") -> None:
        self.rows.append((ok, name, detail))
        line = ("PASS " if ok else "FAIL ") + name
        if detail and not ok:
            line += " :: " + detail
        print(line, flush=True)

    def summary(self) -> int:
        passed = sum(1 for ok, _n, _d in self.rows if ok)
        total = len(self.rows)
        verdict = "PASS" if total and passed == total else "FAIL"
        print("RING PROOF: %s %d/%d" % (verdict, passed, total), flush=True)
        return 0 if verdict == "PASS" else 1


RESULTS = Results()


def log(message: str) -> None:
    print("ring-proof: " + message, flush=True)


def run(cmd: list[str], timeout: int = 120, check: bool = False) -> subprocess.CompletedProcess:
    try:
        done = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        raise SetupError("timed out after %ds: %s" % (timeout, " ".join(cmd)))
    if check and done.returncode:
        raise SetupError("command failed (%d): %s\n%s%s" % (
            done.returncode, " ".join(cmd), done.stdout[-1500:], done.stderr[-1500:]))
    return done


def adb(*args: str, timeout: int = 120, check: bool = False) -> subprocess.CompletedProcess:
    return run([ADB, "-s", SERIAL, *args], timeout=timeout, check=check)


def shell(command: str, timeout: int = 120, check: bool = False) -> subprocess.CompletedProcess:
    return adb("shell", command, timeout=timeout, check=check)


def q(value: str) -> str:
    return shlex.quote(value)


def build_line() -> str:
    helper = os.path.join(HERE, "build-line.sh")
    done = run(["bash", helper, SERIAL], timeout=200)
    return (done.stdout.strip().splitlines() or ["BUILD line unavailable: helper printed nothing"])[-1]


def wait_for_app() -> None:
    done = shell("pidof %s" % PKG)
    if done.stdout.strip():
        return
    raise SetupError("app %s is not running after launch" % PKG)


def restart_app(timeout: int = 30) -> None:
    shell("am force-stop %s" % PKG)
    time.sleep(1)
    done = shell("am start -W -n %s/.ui.MainActivity" % PKG, timeout=timeout)
    if "Error" in done.stdout or done.returncode:
        raise SetupError("could not launch %s: %s" % (PKG, done.stdout[-800:] + done.stderr[-800:]))
    global CHOICE_PORT
    CHOICE_PORT = None
    time.sleep(2)


def stage_fixture(accounts: list[dict]) -> None:
    document = {"version": 1, "accounts": accounts}
    handle, local = tempfile.mkstemp(prefix="lab-ring-fixture-", suffix=".json")
    try:
        with os.fdopen(handle, "w") as out:
            json.dump(document, out)
        adb("push", local, "/data/local/tmp/lab_ring_fixture.json", check=True)
        shell("run-as %s cp /data/local/tmp/lab_ring_fixture.json files/dev_sip_fixture.json"
              % PKG, check=True)
        shell("rm -f /data/local/tmp/lab_ring_fixture.json")
    finally:
        os.unlink(local)


def fixture_account(display: str, user: str) -> dict:
    return {
        "displayName": display,
        "username": user,
        "password": "lab-" + user,       # dummy: the registrar never authenticates
        "domain": SIP_HOST,
        "port": PORT,
        "transport": TRANSPORT.upper(),
        "enabled": True,
        "mediaEncryption": "NONE",
    }


def set_ring(account_key: str, mode: str, path: str | None = None) -> str:
    command = (
        "am broadcast -a org.evensteven.phone.LAB_SET_RING_MODE "
        "-n %s/.service.LabRingModeReceiver --es account_key %s --es mode %s"
        % (PKG, q(account_key), q(mode)))
    if path:
        command += " --es path %s" % q(path)
    shell(command)
    return readback().get(account_key, "")


def readback() -> dict[str, str]:
    shell("am broadcast -a org.evensteven.phone.LAB_GET_RING_MODE "
          "-n %s/.service.LabRingModeReceiver" % PKG)
    time.sleep(1)
    done = shell("run-as %s cat files/lab_ring_mode.txt" % PKG)
    values: dict[str, str] = {}
    for line in done.stdout.splitlines():
        match = re.match(r"lab_ring_mode account=(\S+) value=(.*)$", line.strip())
        if match and match.group(1) != "-":
            values[match.group(1)] = match.group(2)
    return values


FIELD_RE = re.compile(r"(?<![\w-])([a-z_]+)=(\S+)")


def fields(line: str) -> dict[str, str]:
    return dict(FIELD_RE.findall(line.split("ring_decision", 1)[-1]))


def recent_logcat() -> str:
    done = adb("logcat", "-d", "-t", "300")
    keep = [l for l in done.stdout.splitlines()
            if RING_TAG in l or LAB_RING_TAG in l or "SipForeground" in l
            or "Linphone" in l or "sip" in l.lower()]
    return "\n".join((keep or done.stdout.splitlines())[-60:])


def app_listen_ports() -> list[int]:
    """TCP ports the app itself listens on (0.0.0.0/::), read from the app
    uid's /proc/net/tcp entries - the Contact advertises the outbound socket,
    not the listener, so it is not usable as a dial target."""
    listing = shell("pm list packages -U").stdout
    match = re.search(r"org\.evensteven\.phone uid:(\d+)", listing)
    if not match:
        return []
    uid = int(match.group(1))
    ports = []
    for line in shell("cat /proc/net/tcp /proc/net/tcp6").stdout.splitlines():
        parts = line.split()
        if len(parts) < 10 or parts[0] == "sl" or parts[3] != "0A":
            continue
        try:
            owner = int(parts[7])
        except ValueError:
            continue
        if owner != uid:
            continue
        address, _, port = parts[1].partition(":")
        if address in ("00000000", "00000000000000000000000000000000"):
            ports.append(int(port, 16))
    return sorted(set(ports))


def ensure_forwards() -> list[int]:
    """Forward every SIP listener so an inbound INVITE can be sent on a normal
    inbound connection (liblinphone answers 481 on the registration
    connection)."""
    ports = app_listen_ports()
    usable = []
    for port in ports:
        if port not in FORWARDS:
            done = adb("forward", "tcp:%d" % port, "tcp:%d" % port)
            if done.returncode:
                log("adb forward tcp:%d failed: %s"
                    % (port, (done.stderr or done.stdout).strip()[:200]))
                continue
            FORWARDS.add(port)
        usable.append(port)
    if not usable:
        log("no app SIP listener to forward; falling back to the registration connection")
    return usable


def invite(username: str):
    """INVITE to the account. UDP goes straight back to the registration peer;
    TCP needs a forwarded app listener (liblinphone answers 481 on the
    registration connection)."""
    global CHOICE_PORT
    if TRANSPORT == "udp":
        return registrar.invite(username)
    ports = ensure_forwards()
    order = ([CHOICE_PORT] if CHOICE_PORT in ports else []) + [p for p in ports if p != CHOICE_PORT]
    if not order:
        return registrar.invite(username)
    for port in order:
        call = registrar.invite(username, target_port=port)
        if registrar.wait_response(call.call_id, (100, 180, 200, 400, 401, 403, 404, 405, 406,
                                                  408, 415, 416, 420, 423, 480, 481, 482,
                                                  483, 484, 485, 486, 487, 488, 489, 491,
                                                  493, 500, 501, 503, 504, 505, 513), timeout=4):
            CHOICE_PORT = port
            log("INVITE answered through forwarded listener %d" % port)
            return call
        registrar.cancel(call)
    log("no forwarded listener answered; last resort: registration connection")
    return registrar.invite(username)


def wait_ring_stopped(needle: str, timeout: float = 10.0) -> bool:
    """Wait until the app ends the ring for this call, so the next INVITE is clean."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        done = adb("logcat", "-d", "-s", RING_TAG + ":I")
        for candidate in done.stdout.splitlines():
            if "ring_stopped" in candidate and (needle in candidate or needle == "ring_decision"):
                return True
        time.sleep(0.3)
    return False


def ring_once(username: str, uuid: str | None, timeout: int) -> str | None:
    """Send one incoming INVITE and return its ring_decision line (or None)."""
    adb("logcat", "-c")
    call = invite(username)
    needle = "account=sip:%s" % uuid if uuid else "ring_decision"
    deadline = time.time() + timeout
    line = None
    try:
        while time.time() < deadline:
            done = adb("logcat", "-d", "-s", RING_TAG + ":I")
            for candidate in done.stdout.splitlines():
                if "ring_decision" in candidate and needle in candidate:
                    line = candidate.strip()
                    break
            if line:
                break
            time.sleep(0.4)
    finally:
        registrar.cancel(call)
        wait_ring_stopped(needle)
    return line


def expect(name: str, username: str, uuid: str, checks: dict[str, object],
           timeout: int) -> str | None:
    """One ring check. ``checks`` maps field -> expected value or predicate."""
    adb("logcat", "-c")
    call = invite(username)
    needle = "account=sip:%s" % uuid
    deadline = time.time() + timeout
    line = None
    try:
        while time.time() < deadline:
            done = adb("logcat", "-d", "-s", RING_TAG + ":I")
            for candidate in done.stdout.splitlines():
                if "ring_decision" in candidate and needle in candidate:
                    line = candidate.strip()
                    break
            if line:
                break
            time.sleep(0.4)
    finally:
        registrar.cancel(call)
        wait_ring_stopped(needle)
    if line is None:
        RESULTS.add(False, name, "no ring_decision for %s within %ds; logcat: %s"
                    % (needle, timeout, recent_logcat()))
        return None
    got = fields(line)
    problems = []
    for key, wanted in checks.items():
        actual = got.get(key, "")
        if callable(wanted):
            ok = bool(wanted(actual))
            label = getattr(wanted, "label", "predicate")
        else:
            ok = actual == wanted
            label = str(wanted)
        if not ok:
            problems.append("%s=%r (wanted %s)" % (key, actual, label))
    window = adb("logcat", "-d", "-s", RING_TAG + ":I").stdout
    for failed in ("ring_tone_failed", "ring_vibrate_failed"):
        if failed in window:
            problems.append(failed + " appeared in the log window")
    RESULTS.add(not problems, name,
                ("; ".join(problems) + " | " + line) if problems else line)
    return line


def map_account(username: str, display: str, timeout: int) -> str:
    """First call to an account: learn its persisted UUID from ring_decision."""
    line = ring_once(username, None, timeout)
    if line is None:
        raise SetupError("no ring_decision for %s; logcat:\n%s" % (username, recent_logcat()))
    match = re.search(r"account=sip:(\S+)", line)
    if not match:
        raise SetupError("ring_decision without an account key: %s" % line)
    label = re.search(r"label=(.*?) mode=", line)
    log("mapped %s -> sip:%s label=%r" % (username, match.group(1), label.group(1) if label else "?"))
    if label and display not in label.group(1):
        log("note: ring_decision label %r does not contain fixture display name %r; "
            "mapping is by the call in flight, not the label" % (label.group(1), display))
    return match.group(1)


def make_tone() -> tuple[str, str]:
    """A short tone file: real MP3 when ffmpeg exists, else a PCM WAV."""
    folder = tempfile.mkdtemp(prefix="lab-ring-tone-")
    if shutil.which("ffmpeg"):
        path = os.path.join(folder, "proof-tone.mp3")
        done = run(["ffmpeg", "-y", "-v", "error", "-f", "lavfi",
                    "-i", "sine=frequency=440:duration=1", path], timeout=60)
        if done.returncode == 0 and os.path.getsize(path) > 0:
            return path, "proof-tone.mp3"
    path = os.path.join(folder, "proof-tone.wav")
    import wave
    with wave.open(path, "wb") as out:
        out.setnchannels(1)
        out.setsampwidth(2)
        out.setframerate(8000)
        frames = b"".join(
            int(12000 * math.sin(2 * math.pi * 440 * i / 8000)).to_bytes(
                2, "little", signed=True)
            for i in range(8000))
        out.writeframes(frames)
    return path, "proof-tone.wav"


def installed_apk_sha() -> str:
    path = shell("pm path %s" % PKG).stdout
    base = ""
    for line in path.splitlines():
        if line.startswith("package:"):
            base = line.split(":", 1)[1].strip()
            break
    if not base:
        raise SetupError("%s is not installed" % PKG)
    done = subprocess.run([ADB, "-s", SERIAL, "exec-out", "cat " + base],
                          capture_output=True, timeout=120)
    return hashlib.sha256(done.stdout).hexdigest()


def file_sha(path: str) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main(argv: list[str]) -> int:
    global ADB, SERIAL, PORT, registrar
    parser = argparse.ArgumentParser(description="#844 per-account ring proof on one emulator")
    parser.add_argument("--serial", default=os.environ.get("SERIAL", ""),
                        help="adb serial, e.g. emulator-5598 (or $SERIAL)")
    parser.add_argument("--apk", default=os.environ.get("APK", ""),
                        help="optional APK whose sha256 the installed build must match (never installs)")
    parser.add_argument("--port", type=int, default=int(os.environ.get("LAB_SIP_PORT", "15060")),
                        help="host SIP/TCP port for the local registrar (default 15060)")
    parser.add_argument("--timeout", type=int, default=int(os.environ.get("RING_TIMEOUT", "30")),
                        help="seconds to wait for each ring_decision (default 30)")
    parser.add_argument("--keep", action="store_true",
                        help="keep the test ring settings (default: set them back to default)")
    parser.add_argument("--transport", choices=("udp", "tcp"), default="udp",
                        help="SIP transport for the fixture (default udp to the host alias)")
    parser.add_argument("--sip-host", default="10.0.2.2",
                        help="host the emulator registers to (default 10.0.2.2 = the emulator's host)")
    parser.add_argument("--skip-build-line", action="store_true")
    args = parser.parse_args(argv)

    global TRANSPORT, SIP_HOST
    ADB = os.environ.get("ADB", ADB)
    SERIAL = args.serial
    PORT = args.port
    TRANSPORT = args.transport
    SIP_HOST = args.sip_host
    if not SERIAL:
        print("ring-proof: --serial or SERIAL is required", file=sys.stderr)
        return 2

    print(build_line() if not args.skip_build_line else
          "BUILD line skipped (--skip-build-line)", flush=True)
    print("ring-proof: serial=%s port=%d" % (SERIAL, PORT), flush=True)

    try:
        done = adb("get-state", timeout=30)
        if done.stdout.strip() != "device":
            raise SetupError("adb cannot reach %s: %s%s" % (SERIAL, done.stdout, done.stderr))

        if args.apk:
            if not os.path.isfile(args.apk):
                raise SetupError("--apk %s does not exist" % args.apk)
            want, got = file_sha(args.apk), installed_apk_sha()
            if want != got:
                raise SetupError(
                    "installed APK sha256 %s does not match %s (%s); install it with the "
                    "deploy command (es-ship current fix TARGET --who YOU), never adb install"
                    % (got[:12], args.apk, want[:12]))
            log("installed APK matches %s (sha256 %s)" % (args.apk, want[:12]))

        probe = shell("run-as %s ls files" % PKG)
        if probe.returncode:
            raise SetupError(
                "%s is not a debuggable lab build (run-as refused): %s"
                % (PKG, (probe.stderr or probe.stdout).strip()[:300]))
        components = shell("dumpsys package %s" % PKG).stdout
        if "LabRingModeReceiver" not in components:
            raise SetupError(
                "%s on %s has no LabRingModeReceiver: the #844 ring hook is not in this "
                "build (install the combined lab APK)" % (PKG, SERIAL))

        # The ring policy follows the system ringer/DND; ask for normal, then
        # let the ring_decision line report the truth.
        shell("cmd audio set-ringer-mode normal")
        shell("settings put global zen_mode 0")
        shell("cmd notification set_dnd off")

        if TRANSPORT == "tcp":
            adb("reverse", "tcp:%d" % PORT, "tcp:%d" % PORT, check=True)
        registrar = SipLabRegistrar(port=PORT, udp=TRANSPORT == "udp",
                                    advertise=SIP_HOST if TRANSPORT == "udp" else None,
                                    log=lambda line: log("sip: " + line))
        try:
            registrar.start()
        except OSError as error:
            raise SetupError(
                "cannot listen on 127.0.0.1:%d (%s); a previous proof may still hold it "
                "- stop it or pass --port" % (PORT, error))
        try:
            return prove(args)
        finally:
            if not args.keep:
                for key in getattr(prove, "keys", []):
                    set_ring(key, "default")
            for port in sorted(FORWARDS):
                adb("forward", "--remove", "tcp:%d" % port)
            if TRANSPORT == "tcp":
                adb("reverse", "--remove", "tcp:%d" % PORT)
            registrar.stop()
    except SetupError as error:
        print("ring-proof: SETUP FAILED: %s" % error, file=sys.stderr, flush=True)
        return 2
    except Exception as error:  # noqa: BLE001 - a driver must always print a verdict
        print("ring-proof: UNEXPECTED %s: %s" % (error.__class__.__name__, error),
              file=sys.stderr, flush=True)
        return 2


def prove(args) -> int:
    # 1. Account A: stage, start, register, map its UUID.
    log("staging fixture A (ringa)")
    stage_fixture([fixture_account("Lab Ring A", "ringa")])
    restart_app()
    if not registrar.wait_registered("ringa", timeout=90):
        raise SetupError(
            "ringa did not register over SIP/TCP 127.0.0.1:%d within 90 s. Check that the "
            "build has the debug SIP fixture provider and that adb reverse is in place. "
            "logcat:\n%s" % (PORT, recent_logcat()))
    uuid_a = map_account("ringa", "Lab Ring A", args.timeout)

    # 2. Account B: stage, restart (A stays in the store), register, map.
    log("staging fixture B (ringb)")
    stage_fixture([fixture_account("Lab Ring B", "ringb")])
    restart_app()
    for user in ("ringa", "ringb"):
        if not registrar.wait_registered(user, timeout=90):
            raise SetupError("%s did not register after the second fixture import; logcat:\n%s"
                             % (user, recent_logcat()))
    uuid_b = map_account("ringb", "Lab Ring B", args.timeout)
    prove.keys = ["sip:" + uuid_a, "sip:" + uuid_b]
    if uuid_a == uuid_b:
        raise SetupError("both fixture accounts resolved to the same UUID %s" % uuid_a)

    # 3. Modes: A silent, B default.
    value = set_ring("sip:" + uuid_a, "silent")
    RESULTS.add("silent=1" in value, "ring setting A persists as silent", value)
    value = set_ring("sip:" + uuid_b, "default")
    RESULTS.add("tone=system" in value and "silent=0" in value,
                "ring setting B persists as default", value)

    # 4. A silent: no tone player, no vibration.
    expect("ring A silent: no tone, no vibrate", "ringa", uuid_a, {
        "transport": "SIP",
        "mode": "SILENT",
        "tone_started": "false",
        "vibrate": "false",
    }, args.timeout)

    # 5. B default: the system default tone starts.
    line = expect("ring B default: default tone starts", "ringb", uuid_b, {
        "transport": "SIP",
        "tone_started": "true",
        "fallback": "false",
        "tone": lambda t: t != "none",
    }, args.timeout)
    default_tone = fields(line).get("tone", "") if line else ""

    # 6. B custom tone: the picked file is what starts.
    local_tone, tone_name = make_tone()
    adb("push", local_tone, "/data/local/tmp/lab-ring-tone", check=True)
    shell("run-as %s mkdir -p files/ringtones" % PKG, check=True)
    shell("run-as %s cp /data/local/tmp/lab-ring-tone files/ringtones/%s"
          % (PKG, tone_name), check=True)
    shell("rm -f /data/local/tmp/lab-ring-tone")
    device_tone = "/data/user/0/%s/files/ringtones/%s" % (PKG, tone_name)
    value = set_ring("sip:" + uuid_b, "custom", device_tone)
    RESULTS.add("file:" in value, "ring setting B persists as custom", value)
    expect("ring B custom: picked file starts", "ringb", uuid_b, {
        "transport": "SIP",
        "tone_started": "true",
        "tone": "file:" + tone_name,
        "fallback": "false",
    }, args.timeout)

    # 7. B missing custom file: fall back to the system default, never silence.
    missing = "/data/user/0/%s/files/ringtones/does-not-exist.mp3" % PKG
    set_ring("sip:" + uuid_b, "custom", missing)
    expect("ring B missing file: falls back to default", "ringb", uuid_b, {
        "transport": "SIP",
        "tone_started": "true",
        "fallback": "true",
        "tone": default_tone or (lambda t: t != "none"),
    }, args.timeout)

    # 8. A vibrate-only: still no tone (negative check).
    set_ring("sip:" + uuid_a, "vibrate-only")
    expect("ring A vibrate-only: no tone", "ringa", uuid_a, {
        "transport": "SIP",
        "tone_started": "false",
    }, args.timeout)

    # 9. Isolation: with A silent again, B still rings (per-account keys).
    set_ring("sip:" + uuid_a, "silent")
    set_ring("sip:" + uuid_b, "default")
    expect("ring B still rings while A is silent", "ringb", uuid_b, {
        "transport": "SIP",
        "tone_started": "true",
    }, args.timeout)

    return RESULTS.summary()


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
