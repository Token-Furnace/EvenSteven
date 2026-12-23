"""Both phones in a lab PBX call: move the headset audio N times and prove who is heard each time. See README.md.

  swaps.py N OUTDIR --probe SPEECH.wav [--via app|phone|laptop]

One call must play tones and the other speech, so the headset recording shows which call is on. Quiet speech goes into the
winner's Bluetooth microphone only; the PBX records both legs, so the winner must have it and the loser must not.
No loudspeaker: both earpieces are at level 1, and a phone that shows the Speaker route is hung up at once.
Environment, besides ES_SWITCH_PHONES:
  ES_SWAP_CALLS  "NAME=EXTENSION,SIP-URI,tones NAME=EXTENSION,SIP-URI,speech"   lab PBX destinations only
  ES_SWAP_PBX    a command of yours that reaches the PBX:
                   calls                       lists channels, one PJSIP/EXTENSION-id per leg
                   record start CHANNEL TAG    prints the name of the recording, ending in -in.wav
                   record stop EXTENSION
                   rec-get NAME                writes that WAV (what the phone sent) to stdout
"""
import argparse, array, contextlib, json, math, os, re, subprocess, sys, time, wave
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import es_audio_switch as S

CALLS = {}   # name -> (extension, SIP URI, "tones" or "speech"), filled by configure()
PBX = os.environ.get("ES_SWAP_PBX", "")
PROBE_LINKS = r"^(es-test-rec|pw-record|pw-cat)[.:]"
RATE = 16000
SPEECH = None   # --probe: 16 kHz mono speech. A phone's noise suppressor removes tones and tone bursts
MIC_MATCH, MIC_LEVEL = 0.7, 100   # rhythm match with the probe, and peak, in the PBX recording of the leg
DEV = "/org/bluez/hci0/dev_"


def say(*a): print(time.strftime("%H:%M:%SZ", time.gmtime()), *a, flush=True)


def quiet_run(*a, timeout=45):
    p = subprocess.run(a, capture_output=True, text=True, timeout=timeout)
    return p.stdout + p.stderr


def configure():
    S.configure()
    for item in os.environ.get("ES_SWAP_CALLS", "").split():
        m = re.fullmatch(r"(\w+)=(\w+),(sips?:[\w.+*#@:\[\]-]+),(tones|speech)", item)
        if not m: raise S.Refused(f"ES_SWAP_CALLS: cannot read '{item}'")
        CALLS[m[1]] = m[2], m[3], m[4]
    if set(CALLS) != set(S.MAC) or {c[2] for c in CALLS.values()} != {"tones", "speech"}:
        raise S.Refused("ES_SWAP_CALLS must give both phones a call, one with tones and one with speech")
    if not PBX: raise S.Refused("ES_SWAP_PBX is not set")


def laptop_quiet():
    """Refuse when call audio is linked to anything but a recorder, for example the laptop speakers."""
    ours, macs = False, "|".join(m.replace(":", "_") for m in S.MAC.values())
    for l in S.cmd("pw-link", "-l").splitlines():
        if not l.startswith(" "): ours = re.match(rf"bluez_input\.({macs})", l)
        elif ours and "|->" in l and not re.match(PROBE_LINKS, l.split()[1]): raise S.Refused("call audio is linked to " + l.split()[1])


def level(x, f):
    """Amplitude of frequency f in the samples x."""
    k, a, b = 2 * math.cos(2 * math.pi * f / RATE), 0.0, 0.0
    for v in x: a, b = v + k * a - b, a
    return 2 * math.sqrt(max(a * a + b * b - k * a * b, 0)) / max(len(x), 1)


def tonal(x):
    """Share of the power near 500 and 1000 Hz, the two tones of extension 633. Bands, not lines: while the phone
    catches up after a gap it skips a little sound every 20 ms, which spreads a tone over about 50 Hz each side."""
    power = sum(v * v for v in x) / max(len(x), 1) or 1
    return min(1.0, sum(level(x, f) ** 2 for f in [*range(430, 571, 10), *range(900, 1101, 10)]) / 2 / power)


def windows(x, n=RATE // 10): return [x[i:i + n] for i in range(0, len(x) - n + 1, n)]


def health(phone, s):
    d = S.adb(s, "dumpsys battery")
    t, l = (int(re.search(rf"^  {k}: (\d+)", d, re.M)[1]) for k in ("temperature", "level"))
    if t >= 370 or l < 30: raise S.Failed(f"{phone}: {t / 10} C, {l} %")
    return f"{phone} {t / 10}C {l}%"


def channel(ext):
    m = re.search(rf"PJSIP/{ext}-[0-9a-f]+", quiet_run(PBX, "calls"))
    return m and m[0]


def dial(phone, s):
    ext, uri, _ = CALLS[phone]
    S.adb(s, "input keyevent KEYCODE_WAKEUP")   # the phone must have no lock screen, or be unlocked
    S.adb(s, f"am start -a android.intent.action.VIEW -d {uri} -p org.evensteven.phone")
    for _ in range(4):
        time.sleep(2)
        xml = S.adb(s, "uiautomator dump /sdcard/es-ui.xml >/dev/null 2>&1; cat /sdcard/es-ui.xml")
        m = re.search(r'content-desc="Call via SIP: Audio[^"]*"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
        if m: break
    else: raise S.Failed(f"{phone}: no SIP call button")
    a, b, c, d = map(int, m.groups())
    S.adb(s, f"input tap {(a + c) // 2} {(b + d) // 2}")
    if not S.wait(lambda: telecom(s)[0], 20, 0.5): raise S.Failed(f"{phone}: call not active")
    ch = channel(ext)
    if not ch: raise S.Failed(f"{phone}: no PBX leg")
    return ch


def telecom(s):
    """(call active, route name) from Telecom itself, so it works with EvenSteven's remote control switched off."""
    d = S.adb(s, "dumpsys telecom")
    now = d[d.find("mCallAudioManager"):d.find("CallAudioModeStateMachine")]
    route = re.findall(r"Entering state \w*?(Earpiece|Speaker|Bluetooth|Headset)Route|AudioRoute\[Type=TYPE_(\w+)", d)
    return "state=ACTIVE" in now, "".join(route[-1]).upper() if route else "?"


def hangup(s):
    with contextlib.suppress(Exception):
        if "Call id=" in S.adb(s, "dumpsys telecom | sed -n '/mCallAudioManager/,/CallAudioModeStateMachine/p'"): S.adb(s, "input keyevent KEYCODE_ENDCALL")


def no_speaker(serials):
    routes = {}
    for p, s in serials.items():
        active, route = telecom(s)
        if "SPEAKER" in route:
            hangup(s)
            raise S.Failed(f"{p} went to the loudspeaker; hung up")
        routes[p] = f"{'active' if active else 'none'}/{route}"
    return routes


def link(phone):
    dev = DEV + S.MAC[phone].replace(":", "_")
    for _ in range(3):
        if phone in S.gateways(): return
        quiet_run("busctl", "--timeout=40", "call", "org.bluez", dev, "org.bluez.Device1", "ConnectProfile", "s",
                  "0000111f-0000-1000-8000-00805f9b34fb")
        if S.wait(lambda: phone in S.gateways(), 8, 0.5): return
    raise S.Failed(f"{phone}: headset link did not come up")


def tone(path):
    w = wave.open(path, "wb"); w.setparams((1, 2, RATE, 0, "NONE", ""))
    with wave.open(SPEECH) as f: x = array.array("h", f.readframes(f.getnframes()))
    gain = 9000 / max(map(abs, x))
    x = array.array("h", (round(v * gain) for v in x))
    while len(x) < RATE * 4: x += x
    w.writeframes(x[:RATE * 4].tobytes())
    w.close()


def listen(phone, path, tonefile):
    """2.2 s from the headset while the tone goes into its microphone. The player ends before anything is switched."""
    out = S.node(phone, "output")
    if not out: raise S.Failed(f"{phone}: no headset microphone node")
    start = time.time()
    player = subprocess.Popen(["pw-play", "-P", "{ node.name = es-test-play, node.dont-fallback = true, node.dont-move = true, node.dont-reconnect = true }",
                               "--target", out, tonefile], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    try:
        raw = subprocess.run(["timeout", "2.4", *S.recorder(S.source(phone))], capture_output=True).stdout
        dead = player.poll()
    finally:
        player.terminate(); player.wait()
    if dead is not None: say("tone player ended early:", player.returncode, player.stdout.read()[-160:])
    w = wave.open(path, "wb"); w.setparams((1, 2, RATE, 0, "NONE", "")); w.writeframes(raw); w.close()
    return array.array("h", raw[:len(raw) // 2 * 2]), start, time.time()


def heard(phone, x):
    win = windows(x)
    loud = sorted(tonal(q) for q in win if S.peak(q.tobytes()) >= 200)
    share = round(loud[len(loud) // 2], 2) if loud else None
    return dict(windows=len(win), silent=sum(S.peak(q.tobytes()) < S.PEAK for q in win), tonal=share,
                right_call=share is not None and (share > .6) == (CALLS[phone][2] == "tones"))


def envelope(x, rate): return [max(map(abs, x[i:i + rate // 20])) for i in range(0, len(x) - rate // 20 + 1, rate // 20)]


def match(leg, probe):
    """Best correlation of the probe's rhythm (50 ms steps, 1.5 s long) anywhere in this piece of the leg."""
    probe, best = probe[6:36], 0.0
    for o in range(len(leg) - len(probe) + 1):
        a = leg[o:o + len(probe)]
        ma, mb = sum(a) / len(a), sum(probe) / len(probe)
        va, vb = sum((v - ma) ** 2 for v in a), sum((v - mb) ** 2 for v in probe)
        if va and vb: best = max(best, sum((p - ma) * (q - mb) for p, q in zip(a, probe)) / math.sqrt(va * vb))
    return round(best, 2)


def uplink(rows, out, files, began):
    """PBX side: the rhythm of the probe in each leg during each listening time (clock error of the recording start is a few 100 ms)."""
    with wave.open(f"{out}/tone.wav") as w: probe = envelope(array.array("h", w.readframes(w.getnframes())), RATE)
    for p, name in files.items():
        path = f"{out}/{p}-pbx-in.wav"
        with open(path, "wb") as f: subprocess.run([PBX, "rec-get", name], stdout=f, timeout=60)
        with wave.open(path) as w:
            rate = w.getframerate(); x = array.array("h", w.readframes(w.getnframes()))
        for r in rows:
            if "from" not in r: continue
            a, b = (int((r[k] - began[p] + d) * rate) for k, d in (("from", 0), ("to", 0.5)))
            leg = envelope(x[max(a, 0):max(b, 0)], rate)
            r[f"mic_{p}"], r[f"mic_peak_{p}"] = match(leg, probe), max(leg, default=0)
    for r in rows:
        if "from" in r:
            other = next(p for p in CALLS if p != r["target"])
            good = lambda p: r[f"mic_{p}"] >= MIC_MATCH and r[f"mic_peak_{p}"] >= MIC_LEVEL
            r["mic_ok"] = good(r["target"]) and not good(other)


def main(n, out, via="app"):
    os.makedirs(out, exist_ok=True)
    serials = {p: S.serial(p) for p in S.MAC}
    first, second = serials
    say(*(health(p, s) for p, s in serials.items()))
    laptop_quiet()
    tone(f"{out}/tone.wav")
    rows, files, began = [], {}, {}
    try:
        for p, s in serials.items():
            if channel(CALLS[p][0]) or "mCallState=0" not in S.adb(s, "dumpsys telephony.registry"): raise S.Failed(f"{p}: call up")
            S.adb(s, "cmd audio set-ringer-mode SILENT")
            quiet_run("busctl", "call", "org.bluez", DEV + S.MAC[p].replace(":", "_"), "org.bluez.Device1", "Disconnect")
            time.sleep(2)
            S.quiet_earpiece(s, headset=False)
            link(p)
            S.reject(S.gateways()[p][0], True)            # nobody opens audio until it is that phone's turn
        for p, s in serials.items():
            S.quiet_earpiece(s)
            S.reject(S.gateways()[p][0], p != first)      # the first call may open the headset, the second may not
            ch = dial(p, s)
            m = re.search(r"[^ /]*-in\.wav", quiet_run(PBX, "record", "start", ch, f"swap-{p}"))
            began[p] = time.time()
            if not m: raise S.Failed(f"{p}: PBX recording did not start")
            files[p] = m[0]
            say(p, "in call", ch, "links", S.links(), no_speaker(serials))
        for i in range(n):
            target = second if S.links() == [first] else first
            row = dict(i=i, target=target)
            rows.append(row)
            try:
                if i % 5 == 0: say(*(health(p, s) for p, s in serials.items()))
                row["result"] = S.switch(target, via)
                x, row["from"], row["to"] = listen(target, f"{out}/{i:02d}-{target}.wav", f"{out}/tone.wav")
                row.update(heard(target, x), links=S.links(), routes=no_speaker(serials))
                row["ok"] = row["right_call"] and row["links"] == [target] and all(v.startswith("active") for v in row["routes"].values())
            except S.Refused as e: row["error"] = str(e); say(row); break
            except S.Failed as e:
                row["error"] = str(e)
                if "loudspeaker" in str(e) or " C, " in str(e): say(row); break
            say(json.dumps(row))
    finally:
        for p in files: quiet_run(PBX, "record", "stop", CALLS[p][0])
        for s in serials.values(): hangup(s)
        time.sleep(1)
        for p, s in serials.items():
            with contextlib.suppress(Exception): S.reject(S.gateways()[p][0], False)
            with contextlib.suppress(Exception): S.adb(s, "cmd audio set-ringer-mode NORMAL")
        say("links left", S.links(), "PBX legs left", [channel(c[0]) for c in CALLS.values()])
    try: uplink(rows, out, files, began)
    finally: json.dump(rows, open(f"{out}/rows.json", "w"), indent=1)
    say(f"RIGHT CALL HEARD {sum(bool(r.get('ok')) for r in rows)} of {len(rows)}; MICROPHONE RIGHT {sum(bool(r.get('mic_ok')) for r in rows)} of {len(rows)}")


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("n", type=int); ap.add_argument("out")
    ap.add_argument("--probe", required=True); ap.add_argument("--via", choices=["app", "phone", "laptop"], default="app")
    a = ap.parse_args()
    SPEECH = a.probe
    try:
        configure()
        with S.locked(S.LOCK, "a scored recording or another switch is running"): main(a.n, a.out, a.via)
    except (S.Refused, S.Failed) as e: sys.exit(f"{type(e).__name__.upper()}: {e}")
