"""Offline tests: a fake laptop and two fake phones. No Bluetooth, no adb."""
import subprocess, sys, tempfile, unittest
from pathlib import Path
from unittest import mock
sys.path.insert(0, str(Path(__file__).parent))
import es_audio_switch as S

PHONES = "s20=02:00:00:00:00:20,serial20 s25=02:00:00:00:00:25,serial25"   # made-up addresses
S.configure(PHONES)


class Fake:
    """Voice links react to the commands; every command is logged in order."""
    refuses = False
    def __init__(self, live=(), sticky=False, silent=False, deaf=False):
        self.live, self.sticky, self.silent, self.deaf, self.log, self.most = list(live), sticky, silent, deaf, [], len(live)

    def links(self): return list(self.live)
    def gateways(self): return {p: (p, {"Codec": 2, "State": "idle", "RejectSCO": False}) for p in S.MAC}
    def reject(self, path, on): self.log.append(("reject", path, on))
    def profile(self, phone, name):
        self.log.append(("profile", phone, name))
        if name == "off": self.close(phone)
    def close(self, p):
        if not self.sticky and p in self.live: self.live.remove(p)
    def open(self, p):
        if not self.deaf:
            self.live.append(p)
            self.most = max(self.most, len(self.live))
    def cmd(self, *a, **k):
        assert a[-1] == "Activate", a
        self.log.append(("activate", a[4]))
        self.open(a[4])
        return ""
    def adb(self, s, command):
        self.log.append(("tap", s, command))
        (self.close if command.endswith("1 1") else self.open)(s)
        return ""
    def app_start(self, s, command):
        self.log.append((command, s))
        if command == "status": return {"ok": not self.refuses, "error": "no call"}
        (self.open if command == "take" else self.close)(s)
        return {"ok": True, "audio_connected_ms" if command == "take" else "audio_released_ms": 5.1}
    def run(self, target, via):
        with mock.patch.multiple(S, links=self.links, gateways=self.gateways, reject=self.reject, profile=self.profile,
                cmd=self.cmd, adb=self.adb, app_start=self.app_start, app_reply=lambda r: r, serial=lambda p: p, CLOSE_S=0.05, OPEN_S=0.05,
                quiet_earpiece=lambda s: self.log.append(("quiet", s)), hear=lambda p: not self.silent and p in self.live,
                open_chooser=lambda p, s, label: (1, 1) if label == "Phone" else (2, 2)):
            return S.switch(target, via)


class Switch(unittest.TestCase):
    def test_both_ways_never_overlap(self):
        for via in ("phone", "laptop"):
            f = Fake(["s20"])
            out = f.run("s25", via)
            self.assertRegex(out, r"^ACTIVE s25 closed_ms=\d+ open_ms=\d+ total_ms=\d+ heard_ms=\d+ codec=mSBC via=" + via)
            self.assertEqual((f.live, f.most), (["s25"], 1))
            self.assertEqual(f.log[:2], [("quiet", "s20"), ("reject", "s20", True)])   # quiet before anything closes
            self.assertNotIn(("reject", "s20", False), f.log)                          # the loser stays barred

    def test_app_reports_phone_times_and_refuses_first(self):
        f = Fake(["s20"])
        self.assertRegex(f.run("s25", "app"), r"s20_audio_released_ms=5.1 s25_audio_connected_ms=5.1 codec=mSBC via=app$")
        self.assertEqual((f.live, f.most), (["s25"], 1))
        f = Fake(["s20"]); f.refuses = True
        with self.assertRaises(S.Refused): f.run("s25", "app")
        self.assertEqual(f.live, ["s20"])

    def test_app_reply(self):
        p = mock.Mock(); p.communicate.return_value = ('Broadcast completed: result=1, data="{"ok":true,"error":null}"\n', None)
        self.assertEqual(S.app_reply(p), {"ok": True, "error": None})

    def test_stuck_link_opens_nothing_and_cleans_up(self):
        f = Fake(["s20"], sticky=True)
        with self.assertRaises(S.Failed): f.run("s25", "laptop")
        self.assertFalse([x for x in f.log if x[0] == "activate"])
        self.assertIn(("profile", "s20", "audio-gateway"), f.log)
        self.assertEqual(f.log[-2:], [("reject", "s20", False), ("reject", "s25", False)])

    def test_silent_or_missing_link_is_a_failure(self):
        for kw in ({"silent": True}, {"deaf": True}):
            with self.assertRaises(S.Failed): Fake(["s20"], **kw).run("s25", "laptop")
        with self.assertRaises(S.Failed): Fake(["s25"], silent=True).run("s25", "laptop")

    def test_silent_new_link_keeps_the_loser_barred(self):
        f = Fake(["s20"], silent=True)
        with self.assertRaises(S.Failed): f.run("s25", "laptop")
        self.assertNotIn(("reject", "s20", False), f.log)

    def test_none(self):
        f = Fake(["s20", "s25"])
        self.assertRegex(f.run("none", "laptop"), "^ACTIVE none closed_ms=")
        self.assertEqual(f.live, [])
        self.assertEqual(f.log[-2:], [("reject", "s20", False), ("reject", "s25", False)])

    def test_refusals_touch_nothing(self):
        for live in (["s20", "s25"], ["AA:BB:CC:DD:EE:FF"]):
            f = Fake(live)
            with self.assertRaises(S.Refused): f.run("s25", "phone")
            self.assertEqual(f.log, [])
        f = Fake(["s20"])
        f.gateways = lambda: {"s20": ("s20", {})}
        with self.assertRaises(S.Refused): f.run("s25", "phone")
        self.assertEqual(f.log, [])


class Parts(unittest.TestCase):
    def test_configure(self):
        self.addCleanup(S.configure, PHONES)
        S.configure("a=02:00:00:00:00:0a,x,y b=02:00:00:00:00:0b,z")
        self.assertEqual((S.MAC["a"], S.ADB["a"], S.ADB["b"]), ("02:00:00:00:00:0A", ("x", "y"), ("z",)))
        for bad in ("", "a=02:00:00:00:00:0a,x", "a=nonsense,x b=02:00:00:00:00:0b,z", "none=02:00:00:00:00:0a,x b=02:00:00:00:00:0b,z"):
            with self.assertRaises(S.Refused): S.configure(bad)

    def test_links(self):
        text = "Connections:\n\t> ACL 02:00:00:00:00:20 handle 256 state 1 lm PERIPHERAL\n\t> eSCO 02:00:00:00:00:20 handle 257 state 1\n\t< SCO 02:00:00:00:00:25 handle 3 state 1\n"
        with mock.patch.object(S, "cmd", lambda *a, **k: text): self.assertEqual(S.links(), ["s20", "s25"])

    def test_earpiece_volume(self):
        ok = "- STREAM_VOICE_CALL:\n   Muted: false\n   Current: 1 (earpiece): 1, 2 (speaker): 3\n- STREAM_SYSTEM:\n"
        self.assertEqual(S.earpiece_volume(ok), 1)
        self.assertIsNone(S.earpiece_volume("- STREAM_VOICE_CALL:\n   Muted\n- STREAM_SYSTEM:\n   Current: 1 (earpiece): 1\n"))

    def test_row(self):
        xml = '<h><node text="Phone" bounds="[0,0][10,20]"/><node content-desc="Bluetooth laptop" bounds="[0,20][10,40]"/></h>'
        self.assertEqual((S.row(xml, "Phone"), S.row(xml, "Bluetooth"), S.row(xml, "Speaker")), ((5, 10), (5, 30), None))

    def test_peak(self):
        self.assertEqual((S.peak(b""), S.peak(b"\0" * 9), S.peak(b"\x00\x80\x01\x00")), (0, 0, 32768))

    def test_locks(self):
        with tempfile.TemporaryDirectory() as d, mock.patch.multiple(S, PHONES=Path(d), LOCK=Path(d) / "l"), \
                mock.patch.dict(S.os.environ, ES_SWITCH_PHONES=PHONES):
            with S.phone_lease("s20", ["a"]):
                with S.phone_lease("s20", ["a"]): pass
                with self.assertRaises(S.Refused):
                    with S.phone_lease("s20", ["b"]): pass
            with S.locked(S.LOCK, "busy"):
                self.assertEqual(S.main(["hold", "--", "true"]), 3)
                self.assertEqual(S.main(["switch", "s20"]), 3)
            self.assertEqual(S.main(["hold", "--", "sh", "-c", "exit 7"]), 7)


if __name__ == "__main__":
    unittest.main()
