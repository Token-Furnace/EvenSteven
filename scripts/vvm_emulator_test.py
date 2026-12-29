#!/usr/bin/env python3
"""Visual voicemail texts on an emulator: modem -> Android's voicemail filter -> EvenSteven (#1471).

Run on the machine the emulator runs on, with a build that has visual voicemail already installed:

    # Set VVM_TEST_HOST, VVM_TEST_USER and VVM_TEST_PASSWORD for a disposable mailbox.
    python3 scripts/vvm_emulator_test.py --serial emulator-5554

It gives the emulator a TELUS SIM, makes EvenSteven the phone app, turns visual voicemail on in the
app, then sends made-up texts and reads logcat. Nothing leaves the emulator and nothing rings.

Why not the console's `sms pdu`: with the ModemSimulator feature (on by default in current
emulators) it answers OK and the text never reaches Android, while `sms send` does. The simulator
takes `AT+REMOTESMS=<pdu>` from a peer emulator on a local port, so this test does what a peer does.
That command expects the SMS-SUBMIT layout (3GPP TS 23.040 section 9.2.2.2); the simulator builds
the SMS-DELIVER itself and keeps PID, DCS and the user data. Given an SMS-DELIVER it crashes the
emulator.
"""
import argparse
import os
import re
import socket
import subprocess
import sys
import time

APP = "org.evensteven.phone"
CARRIER = "7723"
# 3GPP TS 23.040 section 9.2.3.9: PID 0x40 is "short message type 0": acknowledged, never stored.
TYPE_ZERO, NORMAL = 0x40, 0x00


def pdus(body, pid=TYPE_ZERO, sender=CARRIER, port=5499):
    """SMS-SUBMIT PDUs, 8-bit data; more than one when the body does not fit (TS 23.040 9.2.3.24)."""
    digits = sender + "F" * (len(sender) % 2)
    address = bytes([len(sender), 0x81]) + bytes.fromhex("".join(digits[i + 1] + digits[i] for i in range(0, len(digits), 2)))
    # 9.2.3.24.4: application port addressing, 16 bit, destination then source port.
    ports = b"" if port is None else bytes([5, 4]) + port.to_bytes(2, "big") + (9200).to_bytes(2, "big")
    data = body.encode()
    room = 140 - (len(ports) + 1 if ports else 0)
    if len(data) <= room:
        parts = [(ports, data)]
    else:
        room = 140 - (len(ports) + 6)
        chunks = [data[i:i + room] for i in range(0, len(data), room)]
        parts = [(ports + bytes([0, 3, 7, len(chunks), n]), c) for n, c in enumerate(chunks, 1)]
    out = []
    for header, part in parts:
        ud = bytes([len(header)]) + header + part if header else part
        first = 0x41 if header else 0x01
        out.append((bytes([0, first, 0]) + address + bytes([pid, 0x04, len(ud)]) + ud).hex().upper())
    return out


class Emulator:
    def __init__(self, serial, adb):
        self.adb = [adb, "-s", serial]
        self.console = int(serial.rsplit(":", 1)[1]) - 1 if ":" in serial else int(serial.rsplit("-", 1)[1])
        self.port = self.modem_port()

    def shell(self, command):
        return subprocess.run(self.adb + ["shell", command], capture_output=True, text=True, timeout=60).stdout

    def modem_port(self):
        """The simulator's port is random at each boot: the listener of this emulator that answers AT."""
        listing = subprocess.run(["ss", "-ltnp"], capture_output=True, text=True).stdout
        rows = [(int(p), pid) for p, pid in re.findall(r"(?:127\.0\.0\.1|\[::1\]):(\d+) .*?qemu-system.*?pid=(\d+)", listing)]
        mine = {pid for p, pid in rows if p == self.console}
        for port in sorted({p for p, pid in rows if pid in mine} - {self.console, self.console + 1, 8554}):
            try:
                with socket.create_connection(("::1", port), 3) as s:
                    s.settimeout(2)
                    s.sendall(b"AT+CSQ\r")
                    if b"+CSQ" in s.recv(400):
                        return port
            except OSError:
                pass
        sys.exit("no modem simulator port: run this on the emulator's host, with ModemSimulator on")

    def inject(self, pdu):
        with socket.create_connection(("::1", self.port), 5) as s:
            s.sendall(b"REM0\r")
            time.sleep(0.5)
            s.sendall(("AT+REMOTESMS=" + pdu + "\r").encode())
            time.sleep(1)

    def screen(self):
        return self.shell("input keyevent WAKEUP; wm dismiss-keyguard; uiautomator dump /sdcard/vvm.xml >/dev/null; cat /sdcard/vvm.xml")

    def screen_tap(self, text):
        xml = self.screen()
        m = re.search(r'text="%s"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"' % re.escape(text), xml)
        if m:
            x, y, x2, y2 = map(int, m.groups())
            self.shell(f"input tap {(x + x2) // 2} {(y + y2) // 2}")
        return bool(m)

    def prepare(self):
        sub = re.search(r"_id=(\d+)", self.shell("su 0 content query --uri content://telephony/siminfo --projection _id"))[1]
        # ITelephony.setCarrierTestOverride is call 202 on API 35 and 36. gid1 5455 gives carrier id 1404.
        self.shell(f'su 0 service call phone 202 i32 {sub} s16 302220 s16 302220123456789 s16 89014103211118510720 '
                   's16 5455 s16 "" s16 TELUS s16 TELUS i32 -1 i32 -1')
        time.sleep(12)
        self.shell(f"cmd role add-role-holder android.app.role.DIALER {APP}; "
                   f"for p in READ_PHONE_STATE SEND_SMS RECEIVE_SMS; do pm grant {APP} android.permission.$p; done; "
                   f"am start -n {APP}/.voicemail.VoicemailActivity")
        # A first start after install is slow: wait for the screen. "Turn off" means it is already on.
        for _ in range(15):
            time.sleep(2)
            if self.screen_tap("Accept and turn on") or "Turn off" in self.screen():
                time.sleep(5)
                if "CarrierVoicemailService" in self.shell(f"dumpsys package {APP} | sed -n '/enabledComponents:/,/^ *[a-zA-Z]*:$/p'"):
                    return
        sys.exit("could not turn visual voicemail on in the app (no TELUS SIM, or the build has none)")

    def run(self, items):
        self.shell("logcat -b all -c")
        for item in items:
            self.inject(item)
        time.sleep(5)
        return self.shell("logcat -d -b all -v brief | grep -aE 'EsVoicemail|VVM SMS received|Delivering SMS to|short message type 0|FATAL EXCEPTION'")


def test_cases():
    def field(name):
        value = os.environ.get(name, "")
        if not value or any(c in value for c in ";\r\n"):
            raise ValueError(f"Set {name} to a nonempty test value without semicolons or line breaks")
        return value

    host = field("VVM_TEST_HOST")
    user = field("VVM_TEST_USER")
    password = field("VVM_TEST_PASSWORD")
    prefix = f"//VVM:STATUS:st=R;rc=0;srv={host};ipt=9;u={user};"
    status = prefix + f"pw={password}"
    if len(pdus(status)) != 1:
        raise ValueError("Use a shorter test host and login so the control fits one SMS")
    long_status = prefix + "pad=" + "x" * 134 + f";pw={password}"

    # name, PDUs, what logcat must contain, what it must not contain
    return [
        ("control: plain text reaches InboundSmsHandler", pdus("control", pid=NORMAL, port=None), ["Delivering SMS to"], []),
        ("type zero STATUS reaches the app", pdus(status), ["VVM SMS received", "carrier text STATUS", "login saved"], []),
        ("type zero SYNC reaches the app", pdus("//VVM:SYNC:ev=NM;id=1;c=1;t=v;s=5550100;l=6"), ["carrier text SYNC"], []),
        ("ordinary data text STATUS reaches the app once", pdus(status, pid=NORMAL), ["carrier text STATUS"], ["data text:"]),
        ("another sender cannot set the login", pdus(status, sender="5551234"), [], ["carrier text", "login saved"]),
        ("type zero without the prefix is dropped by Android", pdus("STATUS:st=R;rc=0"), ["short message type 0"], ["EsVoicemail"]),
        ("data text without the prefix reaches the second receiver", pdus("MBOXUPDATE?m=1", pid=NORMAL), ["data text:"], []),
        ("broken STATUS is dropped without a crash", pdus("//VVM:STATUS:;;=;st"), ["short message type 0"], ["FATAL EXCEPTION", "login saved"]),
        # Android hands each part of a type zero text to the filter alone, so a long reply arrives cut.
        ("long type zero STATUS cut before the password saves no login",
         pdus(long_status), ["problem INCOMPLETE_REPLY"], ["login saved"]),
        ("type zero STATUS starts the app when it is not running", pdus(status), ["carrier text STATUS"], []),
    ]


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--serial", default="emulator-5554")
    parser.add_argument("--adb", default="adb")
    args = parser.parse_args()
    try:
        cases = test_cases()
    except ValueError as error:
        parser.error(str(error))
    emulator = Emulator(args.serial, args.adb)
    emulator.prepare()
    failed = 0
    for name, items, wanted, unwanted in cases:
        if "not running" in name:
            emulator.shell(f"input keyevent HOME; am stop-app {APP}")
        log = emulator.run(items)
        bad = [f"missing '{w}'" for w in wanted if w not in log] + [f"unexpected '{u}'" for u in unwanted if u in log]
        failed += bool(bad)
        print("FAIL" if bad else "PASS", name, "; ".join(bad))
    print(f"{len(cases) - failed} of {len(cases)} passed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
