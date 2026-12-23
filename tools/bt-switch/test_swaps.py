"""Offline tests for swaps.py: two fake phones and a fake PBX. No Bluetooth, no adb, no calls."""
import contextlib, io, re, tempfile, unittest
from unittest import mock
import swaps as W
S = W.S
PHONES = "s20=02:00:00:00:00:20,s20 s25=02:00:00:00:00:25,s25"   # made-up addresses; the serial is the name
EXT = {"s20": "100", "s25": "200"}


class World:
    """Calls per phone as (id, PBX channel). Dialling adds one; the end-call key ends the newest one, whoever made it."""
    def __init__(self, busy=(), fail=(), modem="0", speakers_from=None):
        self.calls = {p: [("TC@old", f"PJSIP/{EXT[p]}-0000000a")] if p in busy else [] for p in EXT}
        self.placed, self.fail, self.modem, self.log, self.live = {p: [] for p in EXT}, fail, modem, [], []
        self.checks, self.speakers_from, self.join, self.speaker, self.at_tap, self.log_calls = 0, speakers_from, None, None, None, True

    def adb(self, s, command):
        self.log.append((s, command))
        if command == "dumpsys telecom":
            route = "Speaker" if self.speaker == s and self.calls[s] else "Earpiece"
            return "mCallAudioManager:\n" + "".join(f"[Call id={i}, state=ACTIVE]\n" for i, _ in self.calls[s]) + "CallAudioModeStateMachine\n" \
                   f"Entering state Active{route}Route\n" + "".join(f"PLACE_OUTGOING_CALL (call=[Call id={i}, x\n" for i in self.placed[s])
        if "telephony" in command: return f"mCallState={self.modem}\n mCallState=0\n"
        if "battery" in command: return "  level: 80\n  temperature: 300\n"
        if "mode_ringer" in command: return "1\n"
        if "uiautomator" in command: return 'content-desc="Call via SIP: Audio" bounds="[0,0][2,2]"'
        if "input tap" in command:
            if self.log_calls: self.placed[s].append("TC@new")
            self.calls[s].append(("TC@new", f"PJSIP/{EXT[s]}-0000000b"))
            if self.at_tap: self.calls[s].append(self.at_tap)
        if "ENDCALL" in command and self.calls[s]: self.calls[s].pop()
        return ""

    def pbx(self, *a, timeout=30):
        self.log.append(("pbx", *a))
        if a[:2] in self.fail: raise S.Failed("pbx: timed out")
        if a[0] == "calls": return "\n".join(f"  {c}  Up  cid=1  dialed={'1' if c.endswith('b') else '100'} Playback" for x in self.calls.values() for _, c in x if c)
        if a[0] == "hangup": self.calls = {p: [c for c in x if c[1] != a[1]] for p, x in self.calls.items()}
        return "/spool/leg-in.wav"

    def links_text(self, *a, **k):
        assert a[:2] == ("pw-link", "-l"), a
        self.checks += 1
        bad = self.speakers_from is not None and self.checks >= self.speakers_from
        return f"bluez_input.02_00_00_00_00_20:capture\n  |-> {'alsa_output.speakers' if bad else 'pw-record'}:in\n"

    def switch(self, target, via):
        self.live = [target]
        if self.join: self.calls[target].append(self.join); self.join = None
        return "ACTIVE"

    def run(self, n=2):
        with tempfile.TemporaryDirectory() as d, contextlib.redirect_stdout(io.StringIO()) as self.out, \
                mock.patch.multiple(S, adb=self.adb, cmd=self.links_text, serial=lambda p: p, links=lambda: self.live, switch=self.switch,
                    gateways=lambda: {p: (p, {}) for p in EXT}, reject=lambda *a: self.log.append(("reject", *a)), quiet_earpiece=lambda *a, **k: None,
                    wait=lambda f, *a: f(), node=lambda *a: "mic", source=lambda p: "ear", recorder=lambda x: ["true"]), \
                mock.patch.multiple(W, pbx=self.pbx, quiet_run=lambda *a, **k: "", tone=lambda p: None, uplink=lambda *a: None,
                    CALLS={p: (e, "sip:1@192.0.2.1", k) for (p, e), k in zip(EXT.items(), ("tones", "speech"))}), \
                mock.patch.object(W.time, "sleep", lambda s: None), mock.patch.object(W.subprocess, "run", return_value=mock.Mock(stdout=b"")), \
                mock.patch.object(W.subprocess, "Popen", **{"return_value.poll.return_value": None}) as self.player:
            W.main(n, d)

    def up(self): return [c[0] for x in self.calls.values() for c in x]


class Swaps(unittest.TestCase):
    def setUp(self): S.configure(PHONES)

    def test_good_run_ends_its_calls_and_restores_the_ringer(self):
        w = World(); w.run()
        self.assertEqual((w.up(), w.player.call_count), ([], 2))
        for p in EXT: self.assertIn((p, "cmd audio set-ringer-mode VIBRATE"), w.log)

    def test_phone_already_in_a_call_is_left_alone(self):
        for kw in ({"busy": ["s20"]}, {"busy": ["s25"]}, {"modem": "2"}):
            w = World(**kw)
            with self.assertRaises(S.Refused): w.run()
            self.assertEqual(len(w.up()), len(kw.get("busy", ())))
            self.assertFalse([x for x in w.log if re.search("ENDCALL|hangup|tap|ringer-mode|am start", " ".join(map(str, x)))])

    def test_call_that_comes_in_before_dialling_is_not_hung_up(self):
        w = World(); real = w.adb
        def adb(s, c):
            if s == "s25" and "am start" in c: w.calls[s].append(("TC@in", "PJSIP/200-0000000c"))
            return real(s, c)
        w.adb = adb
        with self.assertRaises(S.Refused): w.run()
        self.assertEqual(w.up(), ["TC@in"])

    def test_call_that_comes_in_during_the_run_is_not_hung_up(self):
        w = World(); w.join = ("TC@in", "PJSIP/200-0000000c"); w.run()
        self.assertEqual(w.up(), ["TC@in"])
        self.assertTrue([x for x in w.log if x[:2] == ("pbx", "hangup") and x[2].endswith("0000000b")])

    def test_call_that_comes_in_while_dialling(self):
        w = World(); w.at_tap = ("TC@in", "modem")               # a SIM call: only our own leg is on the PBX
        with self.assertRaises(S.Failed): w.run()
        self.assertEqual(w.up(), ["TC@in"])
        w = World(); w.at_tap = ("TC@in", "PJSIP/100-0000000c")  # to the same extension: ours is the leg that dialled our number
        with self.assertRaises(S.Failed): w.run()
        self.assertEqual(w.up(), ["TC@in"])

    def test_our_call_without_a_leg_next_to_someone_elses(self):
        for shown in (True, False):                              # their call: on the phone, or so far only on the PBX
            w = World(); real = w.adb
            def adb(s, c):
                r = real(s, c)
                if "input tap" in c: w.calls[s] = [("TC@new", ""), ("TC@in", "PJSIP/100-0000000c")]
                return r if shown else re.sub(r"\[Call id=TC@in.*\n", "", r)
            w.adb = adb
            with self.assertRaises(S.Failed): w.run()
            self.assertIn("PJSIP/100-0000000c", [c for _, c in w.calls["s20"]])
            self.assertFalse([x for x in w.log if x[:2] == ("pbx", "hangup")])

    def test_our_call_missing_from_the_log(self):
        w = World(); w.log_calls = False
        with self.assertRaisesRegex(S.Failed, "not in Telecom's log"): w.run()
        self.assertEqual(w.up(), ["TC@new"])                     # not known as ours: left up and reported
        self.assertIn("not clear whether it is ours", w.out.getvalue())
        self.assertFalse([x for x in w.log if x[:2] == ("pbx", "hangup") or "ENDCALL" in x[1]])
        w = World(); w.log_calls = False; w.at_tap = ("TC@in", "PJSIP/100-0000000c")   # two legs, neither known as ours
        with self.assertRaises(S.Failed): w.run()
        self.assertEqual(len(w.up()), 2)
        self.assertIn("not clear whether it is ours", w.out.getvalue())

    def test_tap_without_a_call_never_ends_someone_elses(self):
        for shown in (True, False):                              # their call: on the phone, or so far only on the PBX
            w = World(); real = w.adb
            def adb(s, c):
                if "input tap" in c: w.calls[s].append(("TC@in", "PJSIP/100-0000000c")); return ""
                r = real(s, c)
                return r if shown else re.sub(r"\[Call id=TC@in.*\n", "", r)
            w.adb = adb
            with self.assertRaises(S.Failed): w.run()
            self.assertEqual(w.up(), ["TC@in"])
            self.assertFalse([x for x in w.log if x[:2] == ("pbx", "hangup") or "ENDCALL" in x[1]])
            self.assertIn("not clear whether it is ours", w.out.getvalue())

    def test_lost_pbx_falls_back_to_the_phone(self):
        w = World(fail=[("hangup", f"PJSIP/{e}-0000000b") for e in EXT.values()]); w.run()
        self.assertEqual(w.up(), [])

    def test_end_call_key_is_not_pressed_next_to_a_sim_call(self):
        w = World(fail=[("hangup", "PJSIP/100-0000000b")]); w.at_tap = ("TC@in", "modem")
        with self.assertRaises(S.Failed): w.run()
        self.assertIn("TC@in", w.up())
        self.assertNotIn(("s20", "input keyevent KEYCODE_ENDCALL"), w.log)
        self.assertIn("s20: our call is still up", w.out.getvalue())

    def test_failed_switch_still_checks_for_speakers(self):
        def broken(target, via): w.live = [target]; w.speaker = "s20"; raise S.Failed("no link")
        w = World(); w.switch = broken; w.run(5)
        self.assertEqual((w.up(), w.out.getvalue().count("loudspeaker"), w.out.getvalue().count("no link")), ([], 1, 1))

    def test_speaker_link_during_a_listen(self):
        w = World(speakers_from=6); w.run(1)                     # 5 = before the only listen, 6 = after it
        self.assertEqual((w.up(), w.player.call_count), ([], 1))
        self.assertIn("call audio is linked to alsa_output.speakers", w.out.getvalue())

    def test_scorer(self):
        import array, math, random
        def tone(*f, n=W.RATE): return array.array("h", (int(sum(4000 * math.sin(2 * math.pi * x * i / W.RATE) for x in f)) for i in range(n)))
        rnd = random.Random(1); noise = array.array("h", (rnd.randint(-4000, 4000) for _ in range(W.RATE)))
        calls = {"a": ("1", "", "tones"), "b": ("2", "", "speech")}
        with mock.patch.object(W, "CALLS", calls):
            for x, a, b in ((tone(500), True, False), (tone(1000), True, False), (tone(700), False, True), (noise, False, True),
                            (tone(200, 300, 700), False, True), (array.array("h", bytes(2 * W.RATE)), False, False)):
                self.assertEqual((W.heard("a", x)["right_call"], W.heard("b", x)["right_call"]), (a, b))
            self.assertEqual(W.heard("a", tone(500, n=W.RATE // 2) + array.array("h", bytes(W.RATE)))["silent"], 5)

    def test_recording_timeout_still_cleans_up(self):
        for verb in ("start", "stop"):
            w = World(fail=[("record", verb)])
            with self.assertRaises(S.Failed): w.run()
            self.assertEqual(w.up(), [])
            self.assertIn("NOT CLEANED UP" if verb == "stop" else "", w.out.getvalue())
            self.assertIn(("reject", "s25", False), w.log)
            self.assertIn(("s20", "cmd audio set-ringer-mode VIBRATE"), w.log)

    def test_unreachable_pbx_is_not_an_idle_phone(self):
        w = World(fail=[("calls",)])
        with self.assertRaises(S.Failed): w.run()
        self.assertFalse([x for x in w.log if "input tap" in x[1]])

    def test_speakers_are_checked_every_time(self):
        good = World(); good.run()
        for k in range(1, good.checks + 1):          # the speaker link appears at any one of the checks
            w = World(speakers_from=k)
            with contextlib.suppress(S.Failed): w.run()
            self.assertEqual((w.up(), w.checks <= k + 1), ([], True))
        w = World(speakers_from=5); w.run()          # 1 start, 2-3 dialled, 4 both up, 5 before the first listen
        self.assertEqual(w.player.call_count, 0)     # nothing was played

    def test_only_a_real_null_sink_is_silent(self):
        def check(factory, links, allowed="quiet"):
            sinks = '[{"name": "quiet", "properties": {"factory.name": "%s"}}]' % factory
            with mock.patch.object(S, "cmd", lambda *a, **k: links if a[0] == "pw-link" else sinks), \
                    mock.patch.dict(W.os.environ, ES_SWAP_SILENT=allowed): W.laptop_quiet()
        call = "bluez_input.02_00_00_00_00_20:capture\n  |-> quiet:playback_FL\n"
        check("support.null-audio-sink", call + "quiet:monitor_FL\n  |-> input.mic:in\n")
        for bad in (("api.alsa.pcm.sink", call), ("support.null-audio-sink", call, ""),
                    ("support.null-audio-sink", call + "quiet:monitor_FL\n  |-> alsa_output.speakers:playback_FL\n"),
                    ("support.null-audio-sink", call + "  |-> alsa_output.speakers:playback_FL\n")):
            with self.assertRaises(W.Stop): check(*bad)

    def test_loudspeaker_ends_the_run(self):
        w = World(); w.speaker = "s25"
        with self.assertRaises(W.Stop): w.run()
        self.assertEqual(w.up(), [])


if __name__ == "__main__":
    unittest.main()
