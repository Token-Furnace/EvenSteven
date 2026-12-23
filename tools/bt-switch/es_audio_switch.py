"""Give a Linux laptop's one Bluetooth voice link (SCO) to one of two phones. Lab tool, see README.md.

  es_audio_switch.py switch status
  es_audio_switch.py switch PHONE|none [--via app|phone|laptop] [--who NAME[,NAME]]
  es_audio_switch.py hold -- CMD...      run a scored recording; switching is refused until CMD ends

The laptop plays the headset (HFP hands-free side). Both phones stay connected; only the voice link moves: close the old
one, wait until it is really gone, open the new one. Never two at once (README.md says why).
  --via app     (default) EvenSteven's debug-build command (HeadsetSwitchReceiver, adb only); also prints the phones' own times
  --via phone   tap EvenSteven's route button through scripts/es-remote and adb
  --via laptop  card profile off closes, Telephony Activate (AT+BCC) opens
  --who         names under which the caller already holds the phone lock files
The phones come from the environment, exactly two:
  ES_SWITCH_PHONES="NAME=BLUETOOTH-ADDRESS,ADB-SERIAL[,ADB-SERIAL] NAME=..."
Exit: 0 audio heard from the phone (for none: no link left), 2 usage, 3 refused, nothing switched, 4 failed or timed out.
After a switch the losing phone may not open a voice link (RejectSCO) until it is switched to, `none` runs, or it reconnects.
"""
import argparse, array, contextlib, fcntl, json, os, re, selectors, subprocess, sys, time
import xml.etree.ElementTree as ET
from pathlib import Path

MAC, ADB = {}, {}   # filled by configure()
ES_REMOTE = os.environ.get("ES_REMOTE", str(Path(__file__).resolve().parents[2] / "scripts" / "es-remote"))
CODEC = {1: "CVSD", 2: "mSBC", 3: "LC3-SWB"}
SERVICE = "org.pipewire.Telephony"
AG, TRANSPORT = SERVICE + ".AudioGateway1", SERVICE + ".AudioGatewayTransport1"
RECEIVER = "org.evensteven.phone/.lab.HeadsetSwitchReceiver"
CLOSE_S, OPEN_S, HEAR_S = 3.0, 5.0, 4.0
PEAK = 60   # 16-bit sample level: above digital silence and dither, far below a test tone or speech
RUN = Path(os.environ.get("XDG_RUNTIME_DIR", f"/run/user/{os.getuid()}"))
LOCK = RUN / "es-bt-switch.lock"
PHONES = Path(os.environ.get("ES_PHONE_LOCKDIR", RUN / "es-bt-switch-phones"))


class Refused(Exception): code = 3
class Failed(Exception): code = 4


def configure(text=None):
    """Read the two phones from ES_SWITCH_PHONES (see the top of this file)."""
    MAC.clear(); ADB.clear()
    for item in (os.environ.get("ES_SWITCH_PHONES", "") if text is None else text).split():
        m = re.fullmatch(r"(\w+)=((?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}),(\S+)", item)
        if not m or m[1] in ("none", "status"):
            raise Refused(f"ES_SWITCH_PHONES: cannot read '{item}'")
        MAC[m[1]], ADB[m[1]] = m[2].upper(), tuple(m[3].split(","))
    if len(MAC) != 2:
        raise Refused("ES_SWITCH_PHONES must name exactly two phones: NAME=BLUETOOTH-ADDRESS,ADB-SERIAL")


def cmd(*args, timeout=10):
    try:
        p = subprocess.run(args, capture_output=True, text=True, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired) as e:
        raise Failed(f"{args[0]}: {e}") from None
    if p.returncode:
        raise Failed(f"{' '.join(args[:4])}: {(p.stderr or p.stdout).strip()[:200]}")
    return p.stdout


def links():
    """Phones (or unknown addresses) that have a voice link now."""
    names = {m: p for p, m in MAC.items()}
    found = re.findall(r"\be?SCO\s+((?:[0-9A-F]{2}:){5}[0-9A-F]{2})", cmd("hcitool", "con", timeout=3), re.I)
    return [names.get(m.upper(), m.upper()) for m in found]


def gateways():
    """Connected phones: name -> (D-Bus path, voice link properties). Found by address, never by agN number."""
    raw = cmd("busctl", "--user", "--json=short", "call", SERVICE, "/org/pipewire/Telephony",
              "org.freedesktop.DBus.ObjectManager", "GetManagedObjects")
    out = {}
    for path, ifaces in json.loads(raw)["data"][0].items():
        address = ifaces.get(AG, {}).get("Address", {}).get("data", "").upper()
        for phone, mac in MAC.items():
            if address == mac:
                out[phone] = path, {k: v["data"] for k, v in ifaces.get(TRANSPORT, {}).items()}
    return out


def reject(path, on):
    cmd("busctl", "--user", "set-property", SERVICE, path, TRANSPORT, "RejectSCO", "b", "true" if on else "false")


def profile(phone, name):
    cmd("pactl", "set-card-profile", "bluez_card." + MAC[phone].replace(":", "_"), name)


def wait(test, seconds, step=0.02):
    end = time.monotonic() + seconds
    while True:
        value = test()
        if value or time.monotonic() >= end:
            return value
        time.sleep(step)


# --- phone side -------------------------------------------------------------------------------------------------------
def serial(phone):
    ready = {l.split("\t")[0] for l in cmd("adb", "devices").splitlines() if l.endswith("\tdevice")}
    for s in ADB[phone]:
        if s in ready:
            return s
    raise Refused(f"{phone}: no adb connection")


def adb(s, command):
    return cmd("adb", "-s", s, "shell", command, timeout=15)


def remote(s, *args):
    return cmd(ES_REMOTE, "--serial", s, *args, timeout=15)


def app_route(s):
    call = json.loads(remote(s, "seen")).get("call") or {}
    return call.get("state"), call.get("audioRoute")


def earpiece_volume(dump):
    m = re.search(r"^- STREAM_VOICE_CALL:.*?Current:[^\n]*\(earpiece\): (\d+)", dump, re.S | re.M)
    return int(m[1]) if m and "\n- STREAM_" not in m[0][1:] else None


def quiet_earpiece(s, headset=True):
    """The phone that loses Bluetooth falls back to its earpiece. Lab rule: keep it at level 1, and read it back."""
    level = earpiece_volume(adb(s, "dumpsys audio"))
    for _ in range(3):
        if level == 1:
            return
        # Android 13 has no set-device-volume; there the plain command sets the output in use, so it only
        # reaches the earpiece while no headset is connected.
        adb(s, "cmd audio set-device-volume 0 1 1; case $(getprop ro.build.version.sdk) in 3[0-3]) "
               "cmd media_session volume --stream 0 --set 1;; esac" if not headset else "cmd audio set-device-volume 0 1 1")
        time.sleep(0.5)
        level = earpiece_volume(adb(s, "dumpsys audio"))
    if level == 1:
        return
    raise Refused(f"earpiece volume reads {level}, not 1")


def row(xml, label):
    """Tap point of one row in EvenSteven's route chooser."""
    for n in ET.fromstring(xml).iter("node"):
        text = (n.get("text") or n.get("content-desc") or "").strip()
        b = [int(x) for x in re.findall(r"\d+", n.get("bounds") or "")]
        if len(b) == 4 and (text == label or (label == "Bluetooth" and text.startswith("Bluetooth "))):
            return (b[0] + b[2]) // 2, (b[1] + b[3]) // 2
    return None


def app_start(s, command):
    """Send take/release to EvenSteven's debug receiver. Runs beside us, so the laptop sees the link change on its own."""
    return subprocess.Popen(["adb", "-s", s, "shell", f"am broadcast --receiver-foreground -n {RECEIVER} --es command {command}"],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)


def app_reply(p):
    try:
        out = p.communicate(timeout=10)[0]
    except subprocess.TimeoutExpired:
        p.kill()
        raise Failed("app: no reply in 10 s") from None
    m = re.search(r'data="(\{.*\})"', out, re.S)
    if not m:
        raise Failed("app: no JSON reply: " + out.strip()[-200:])
    return json.loads(m[1])


def app_live(phone, s):
    """Refuse before anything closes if the app would refuse: wrong build, no call, or no headset."""
    reply = app_reply(app_start(s, "status"))
    if not reply.get("ok"):
        raise Refused(f"{phone}: {reply.get('error')}")


def open_chooser(phone, s, label):
    """Open the chooser before the clock starts, so the switch itself is one tap."""
    state, _ = app_route(s)
    if state != "active":
        raise Refused(f"{phone}: no active EvenSteven call (state {state}); --via phone needs one")
    remote(s, "act", "incall_audio_route", "tap")
    time.sleep(1)
    if app_route(s)[1] == "SPEAKER":
        remote(s, "act", "incall_hangup_button", "tap")
        raise Failed(f"{phone}: the route button went to the loudspeaker; call hung up at once")
    point = row(adb(s, "uiautomator dump /sdcard/es-ui.xml >/dev/null 2>&1; cat /sdcard/es-ui.xml"), label)
    if not point:
        adb(s, "input keyevent BACK")
        raise Refused(f"{phone}: no '{label}' row in the route chooser")
    return point


# --- proof ------------------------------------------------------------------------------------------------------------
def node(phone, kind):
    """PipeWire node of the phone's call: kind input = what the phone sends us, output = its headset microphone.
    With the phone as audio gateway these are streams, not sources/sinks, so pactl does not list them."""
    m = re.search(rf'node\.name = "(bluez_{kind}\.{MAC[phone].replace(":", "_")}[^"]*)"', cmd("pw-cli", "ls", "Node"))
    return m and m[1]


def source(phone):
    return node(phone, "input")


def recorder(name):
    """Raw 16 kHz mono from one node to stdout. It ends with the node instead of moving to another device."""
    return ["pw-record", "-P", "{ node.name = es-test-rec, node.dont-fallback = true, node.dont-move = true, node.dont-reconnect = true }",
            "--target", name, "--raw", "--format", "s16", "--rate", "16000", "--channels", "1", "--latency", "20ms", "-"]


def peak(data):
    samples = array.array("h", data[:len(data) // 2 * 2])
    return max((abs(x) for x in samples), default=0)


def hear(phone):
    """True once the phone's own audio is not silent. A link alone proves nothing: a silenced one still looks connected."""
    name = wait(lambda: source(phone), HEAR_S)
    if not name:
        return False
    p = subprocess.Popen(recorder(name), stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    try:
        with selectors.DefaultSelector() as sel:
            sel.register(p.stdout, selectors.EVENT_READ)
            end = time.monotonic() + HEAR_S
            while time.monotonic() < end:
                if sel.select(0.1):
                    data = os.read(p.stdout.fileno(), 65536)
                    if not data:
                        return False
                    if peak(data) >= PEAK:
                        return True
        return False
    finally:
        p.kill()
        p.wait()
        p.stdout.close()


# --- locks ------------------------------------------------------------------------------------------------------------
@contextlib.contextmanager
def locked(path, busy):
    with open(path, "a") as f:
        try:
            fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Refused(busy) from None
        yield


@contextlib.contextmanager
def phone_lease(phone, who):
    """One lock file per phone, so two people do not drive it at once. Held by one of `who` is fine."""
    PHONES.mkdir(parents=True, exist_ok=True)
    note = PHONES / f"{phone}.who"
    with open(PHONES / f"{phone}.lock", "a") as f:
        try:
            fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
            note.write_text(f"{','.join(who) or 'es_audio_switch'} since {time.strftime('%H:%MZ', time.gmtime())}\n")
        except BlockingIOError:
            holder = (note.read_text().split() or ["?"])[0] if note.exists() else "?"
            if holder not in who:
                raise Refused(f"{phone} is held by {holder}; name it with --who if you agreed") from None
        yield


# --- the switch -------------------------------------------------------------------------------------------------------
def switch(target, via):
    agents = gateways()
    if target != "none":
        missing = [p for p in MAC if p not in agents]
        if missing:
            raise Refused("not connected as headset: " + ", ".join(missing) + " (this command never connects)")
    live = links()
    unknown = [x for x in live if x not in MAC]
    if unknown:
        raise Refused("voice link of another device: " + ", ".join(unknown))
    losers = [p for p in live if p != target]
    if target in live and losers:
        raise Refused("two voice links are up; run `switch none` first")
    if target == "none" and not losers:
        for path, _ in agents.values():
            reject(path, False)
        return "ACTIVE none, nothing to close"
    if target in live:
        if not hear(target):
            raise Failed(f"{target} already has the link but no sound was heard")
        return f"ACTIVE {target} already, audio heard"

    # Everything slow or refusable happens before the clock starts and before anything is closed.
    serials = {p: serial(p) for p in losers}
    for p in losers:
        quiet_earpiece(serials[p])
    taps = {}
    if via == "phone":
        try:
            if target != "none":
                serials[target] = serial(target)
                taps[target] = open_chooser(target, serials[target], "Bluetooth")
            for p in losers:
                taps[p] = open_chooser(p, serials[p], "Phone")
        except (Refused, Failed):
            for p in taps:                      # leave no chooser open on the other phone
                with contextlib.suppress(Failed):
                    adb(serials[p], "input keyevent BACK")
            raise

    if via == "app":
        if target != "none":
            serials[target] = serial(target)
        for p, s in serials.items():
            app_live(p, s)

    profile_off = []
    replies = {}
    done = False
    try:
        t0 = time.monotonic()
        for p in losers:
            reject(agents[p][0], True)          # it may not grab the link back
            if via == "phone":
                adb(serials[p], "input tap %d %d" % taps[p])
            elif via == "app":
                replies[p] = app_start(serials[p], "release")
            else:
                profile_off.append(p)
                profile(p, "off")
        if not wait(lambda: not links(), CLOSE_S):
            raise Failed(f"voice link of {', '.join(links())} did not close in {CLOSE_S:.0f} s; nothing opened")
        closed = time.monotonic()
        times = f"closed_ms={ms(t0, closed)}"
        if target == "none":
            done = True
            return "ACTIVE none " + times

        path = agents[target][0]
        reject(path, False)
        if via == "phone":
            adb(serials[target], "input tap %d %d" % taps[target])
        elif via == "app":
            replies[target] = app_start(serials[target], "take")
        else:
            profile(target, "audio-gateway")    # in case an earlier switch left it off
            try:
                cmd("busctl", "--user", "call", SERVICE, path, TRANSPORT, "Activate")
            except Failed as e:                 # the phone may have opened it by itself in between
                if target not in links():
                    raise Failed(f"Activate: {e}") from None
        if not wait(lambda: target in links(), OPEN_S):
            raise Failed(f"{target} opened no voice link in {OPEN_S:.0f} s ({times})")
        opened = time.monotonic()
        times += f" open_ms={ms(closed, opened)} total_ms={ms(t0, opened)}"
        if not hear(target):
            raise Failed(f"{target} has the link but no sound was heard ({times}); is anything playing on that call?")
        times += f" heard_ms={ms(t0, time.monotonic())}"
        for p, reply in replies.items():
            got = app_reply(reply)
            if not got.get("ok"):
                raise Failed(f"{p} app: {got.get('error')} ({times})")
            times += "".join(f" {p}_{k}={got[k]}" for k in ("audio_released_ms", "audio_connected_ms") if k in got)
        codec = gateways().get(target, ("", {}))[1].get("Codec")
        done = True
        return f"ACTIVE {target} {times} codec={CODEC.get(codec, codec)} via={via}"
    finally:
        # Give the cards back; RejectSCO still protects a loser after a good switch.
        for p in profile_off:
            with contextlib.suppress(Failed):
                profile(p, "audio-gateway")
        # Never unbar a loser while the new link is up (e.g. up but silent): that could make two links.
        new_link = target != "none"
        with contextlib.suppress(Failed):
            new_link = target in links()
        if not new_link and (not done or target == "none"):
            for path, _ in agents.values():
                with contextlib.suppress(Failed):
                    reject(path, False)


def ms(a, b):
    return round((b - a) * 1000)


def status():
    live, agents = links(), gateways()
    out = ["ACTIVE " + (",".join(live) or "none")]
    for p in MAC:
        props = agents.get(p, (None, None))[1]
        out.append(f"  {p}: " + ("not connected as headset" if props is None else
                   f"connected, state={props.get('State')} codec={CODEC.get(props.get('Codec'), props.get('Codec'))} "
                   f"RejectSCO={props.get('RejectSCO')}"))
    return "\n".join(out)


def main(argv):
    if argv[:2] == ["hold", "--"] and argv[2:]:
        try:
            with locked(LOCK, "a switch or another recording is running"):
                return subprocess.run(argv[2:]).returncode
        except Refused as e:
            print(f"REFUSED: {e}", file=sys.stderr)
            return e.code
    ap = argparse.ArgumentParser(prog="es_audio_switch.py", usage=__doc__, add_help=False)
    ap.add_argument("verb", choices=["switch"])
    ap.add_argument("target", help="phone name, none or status")
    ap.add_argument("--via", choices=["phone", "app", "laptop"], default="app")
    ap.add_argument("--who", default="")
    a = ap.parse_args(argv)
    try:
        configure()
        if a.target not in (*MAC, "none", "status"):
            raise Refused(f"unknown phone {a.target}; ES_SWITCH_PHONES has {', '.join(MAC)}")
        if a.target == "status":
            print(status())
            return 0
        who = [w for w in a.who.split(",") if w]
        with locked(LOCK, "a scored recording or another switch is running"), \
                phone_lease(sorted(MAC)[0], who), phone_lease(sorted(MAC)[1], who):
            print(switch(a.target, a.via))
        return 0
    except (Refused, Failed) as e:
        print(f"{type(e).__name__.upper()}: {e}", file=sys.stderr)
        return e.code


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
