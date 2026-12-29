#!/usr/bin/env python3
"""A stand-in for the TELUS visual voicemail service: setup texts and mailbox, without a phone (#1471).

Answers are copied from captures of the real service (Courier-IMAP, 27 to 29 December 2026): the same
lines in the same order, the same flags, the same delays. Two server names serve one mailbox with
different message numbers, as TELUS does, and any new message may move the mailbox to the other one.

    vvm_fake_telus.py serve [--pack DIR] [--port 143] [--serial emulator-5554]
        Runs the mailbox. With --serial it also plays the text side on that emulator: it sees the
        app's Activate/Deactivate/Status text in logcat and answers it with STATUS and SYNC texts.
        Run it on the emulator's host. First: `prepare`.
    vvm_fake_telus.py prepare --serial emulator-5554
        Gives the emulator a TELUS SIM, makes EvenSteven the phone app, grants its permissions and
        points both server names at this machine. Does not turn visual voicemail on: the app does.
    vvm_fake_telus.py ctl COMMAND [ARGS]     changes the running service:
        new [CALLER] [FILE.amr] [SECONDS] [move|stay]   somebody leaves a message
        remove UID | hear UID                           done by another client; UID of the current server
        move                                            only the mailbox moves (STATUS text)
        fault NAME [VALUE] | fault clear                see FAULTS below; `fault` lists the active ones
        rtt MS | limit N | status FIELDS | text BODY    delay, mailbox size, raw STATUS fields, raw text
        renumber                                        new UIDVALIDITY and message numbers
        state | wire                                    JSON of the mailbox | the last session's lines

A pack is a directory with mailbox.json ({"messages": [{"file", "caller", "secs", "at", "flags"}]}) and
its .amr files. Without one, made-up messages with silent audio are used. Login and numbers are made up.
"""
import argparse
import base64
import hashlib
import json
import os
import re
import secrets
import socket
import socketserver
import subprocess
import sys
import threading
import time

HOSTS = ("vvmvwest.mobility.ca", "vvmveast.mobility.ca")
USER = "5550100101@vvm.lab.tst"[:21]
CAPS = "IMAP4rev1 UIDPLUS CHILDREN NAMESPACE THREAD=ORDEREDSUBJECT THREAD=REFERENCES SORT QUOTA IDLE "
ORDER = ["\\Draft", "\\Answered", "\\Flagged", "\\Seen", "\\Deleted", "\\Recent", "\\UNHEARD"]
CONTROL = ("127.0.0.1", 7723)
APP = "org.evensteven.phone"

FAULTS = {
    "refuse": "connections are closed at once",
    "busy": "greets with BYE, as a full server does",
    "login": "every login is refused (tagged NO)",
    "slow": "VALUE ms before every answer line",
    "stall": "stops answering at the command starting with VALUE, keeps the connection open",
    "drop": "closes the connection at the command starting with VALUE",
    "cut": "closes after VALUE bytes of a recording",
    "no": "tagged NO for commands starting with VALUE",
    "noaudio": "messages have no audio part",
    "garbage": "audio is not a recording",
    "wav": "audio is labelled audio/wav",
    "late": "a new message is listed only VALUE seconds after its text",
    "notext": "no texts are sent at all",
    "starttls": "offers STARTTLS but cannot do it",
}


def silent_amr(seconds):
    """AMR-NB 12.2 kbit/s frames of digital silence (RFC 4867 section 5)."""
    return b"#!AMR\n" + (b"\x3c" + bytes(31)) * (seconds * 50)


def made_up_pack():
    now = int(time.time())
    return [{"caller": f"555010011{i}", "secs": s, "at": now - age, "flags": flags, "audio": silent_amr(s)}
            for i, (s, age, flags) in enumerate([(9, 11 * 86400, ["\\Flagged", "\\UNHEARD"]), (4, 10 * 86400, ["\\Flagged", "\\UNHEARD"]),
                                                 (14, 86400, ["\\Seen"]), (15, 3600, ["\\UNHEARD"])])]


class Telus:
    def __init__(self, pack=None, rtt=75, serial=None):
        self.lock = threading.RLock()
        if pack:
            messages = json.load(open(os.path.join(pack, "mailbox.json")))["messages"]
            for m in messages:
                m["audio"] = open(os.path.join(pack, os.path.basename(m["file"])), "rb").read()
        else:
            messages = made_up_pack()
        self.pack, self.rtt, self.serial = pack, rtt, serial
        self.messages = sorted(messages, key=lambda m: m["at"])
        self.validity = {HOSTS[0]: 1700000001, HOSTS[1]: 1700000977}
        self.next_uid = {HOSTS[0]: 2, HOSTS[1]: 9}
        for m in self.messages:
            self.number(m)
        self.host, self.password, self.limit = HOSTS[0], self.new_password(), 25
        self.faults, self.wire, self.port, self.active, self.sms_id = {}, [], 143, False, 100
        self.phone = None

    @staticmethod
    def new_password():
        return "".join(secrets.choice("23456789") for _ in range(8))

    def number(self, m):
        m["uid"] = {}
        for h in HOSTS:
            m["uid"][h] = self.next_uid[h]
            self.next_uid[h] += 1

    def fault(self, name):
        return self.faults.get(name)

    # --- texts ---------------------------------------------------------------------------------
    def status_text(self):
        return (f"//VVM:STATUS:st=R;rc=0;dn=555010;srv={self.host};u={USER};ipt={self.port};"
                f"pw={self.password};pw_len=4-99")

    def sync_text(self, message=None):
        self.sms_id += 1
        if message is None:
            return f"//VVM:SYNC:ev=MBU;id={1000000000 + self.sms_id};c=0"
        when = time.strftime("%d/%m/%Y %H:%M +0000", time.gmtime(message["at"]))
        unheard = sum("\\UNHEARD" in m["flags"] for m in self.messages)
        return f"//VVM:SYNC:ev=NM;id={self.sms_id % 100};c={unheard};t=v;s={message['caller']};dt={when};l={message['secs']}"

    def send(self, *texts):
        """Each text with the pause before it, in order, off the caller's thread."""
        def run():
            for pause, text in texts:
                time.sleep(pause)
                if self.phone and not self.fault("notext"):
                    self.phone.text(text() if callable(text) else text)
        threading.Thread(target=run, daemon=True).start()

    def on_app_text(self, kind):
        print("app sent", kind, flush=True)
        if kind == "Activate":
            self.active = True
            # Seen in both orders on the real line; the second STATUS is not always there.
            self.send((0.7, self.status_text), (0.5, self.status_text), (0.3, self.sync_text))
        elif kind == "Status":
            self.send((0.8, self.status_text))
        elif kind == "Deactivate":
            self.active = False
            self.send((0.8, "//VVM:STATUS:st=U;rc=0"))

    # --- changes -------------------------------------------------------------------------------
    def new(self, caller="5550100177", file=None, secs=None, move="move"):
        with self.lock:
            if len(self.messages) >= self.limit:
                return "mailbox full: the caller hears that and no message is stored"
            if file:
                audio = open(file if os.path.isabs(file) else os.path.join(self.pack or ".", file), "rb").read()
                seconds = int(secs or max(1, (len(audio) - 6) // 1600))
            else:
                seconds = int(secs or 5)
                audio = silent_amr(seconds)
            m = {"caller": caller, "secs": seconds, "at": int(time.time()), "flags": ["\\UNHEARD", "\\Recent"], "audio": audio}
            self.number(m)
            m["listed"] = time.time() + float(self.fault("late") or 0)
            self.messages.append(m)
            if move == "move":
                self.move()
                self.send((0.5, self.status_text), (0.4, self.status_text), (0.5, lambda: self.sync_text(m)))
            else:
                self.send((1, lambda: self.sync_text(m)))
            return json.dumps(m["uid"])

    def move(self):
        self.host = HOSTS[1 - HOSTS.index(self.host)]
        self.password = self.new_password()

    def renumber(self):
        for h in HOSTS:
            self.validity[h] += 1000
            self.next_uid[h] += 40
        for m in self.messages:
            self.number(m)

    def by_uid(self, uid):
        return next(m for m in self.messages if m["uid"][self.host] == int(uid))

    def command(self, args):
        name, rest = args[0], args[1:]
        with self.lock:
            if name == "new":
                return self.new(*rest)
            if name == "remove":
                self.messages.remove(self.by_uid(rest[0]))
                self.send((0.5, self.sync_text))
            elif name == "hear":
                hear(self.by_uid(rest[0]))
                self.send((0.5, self.sync_text))
            elif name == "move":
                self.move()
                self.send((0.2, self.status_text))
            elif name == "renumber":
                self.renumber()
            elif name == "fault":
                if rest == ["clear"]:
                    self.faults.clear()
                elif rest:
                    if rest[0] not in FAULTS:
                        return "unknown fault; known: " + json.dumps(FAULTS, indent=1)
                    self.faults[rest[0]] = rest[1] if len(rest) > 1 else "1"
                return json.dumps(self.faults)
            elif name in ("rtt", "limit"):
                setattr(self, name, int(rest[0]))
            elif name == "status":
                self.send((0.1, "//VVM:STATUS:" + rest[0]))
            elif name == "text":
                self.send((0.1, rest[0]))
            elif name == "wire":
                return "\n".join(self.wire)
            elif name != "state":
                return __doc__
            return json.dumps({"host": self.host, "active": self.active, "limit": self.limit, "faults": self.faults, "messages": [
                {k: v for k, v in m.items() if k != "audio"} for m in self.messages]}, indent=1)

    def mail(self, m):
        """The message as the carrier's mailbox stores it."""
        date = time.strftime("%a, %d %b %Y %H:%M:%S +0000", time.gmtime(m["at"]))
        audio = b"not a recording" if self.fault("garbage") else m["audio"]
        body = base64.encodebytes(audio).decode().replace("\n", "\r\n")
        kind = "audio/wav" if self.fault("wav") else "audio/amr"
        bound = "NextPart_movius_multipart_voice_message"
        head = (f"Date: {date}\nFrom: {m['caller']}@domain.com\nTo: 5550100101\nMessage-ID: <{m['at']}@example.invalid>\n"
                f"Subject: Voice Message From {m['caller']}\nMime-Version: 1.0\nContent-Type: multipart/mixed;\n boundary={bound};\n"
                " charset=UTF-8\nContent-Transfer-Encoding: 7bit\nSensitivity: normal\nImportance: normal\nX-IPMsgType: 1\n"
                f"X-MCPDuration: {m['secs']}\nX-MCPRestricted: 0\nX-AppleVM-Message-Version: 1.0\nX-MCPTimeZone: Canada/Eastern\n\n"
                "This is a MIME-formatted message. If you see this text it means that your\nE-mail software does not support "
                f"MIME-formatted messages.\n--{bound}\nContent-Type: text/plain;\n charset=UTF-8\nContent-Transfer-Encoding: base64\n\n\n")
        part = (f"--{bound}\nContent-Type: {kind};\n charset=UTF-8\nContent-Transfer-Encoding: base64\nContent-Disposition: attachment;\n"
                f" filename=vm_{m['caller']}_{time.strftime('%Y%m%d_%H%M', time.gmtime(m['at']))}.amr\nContent-Description: Voice-message\n"
                f"Content-Duration: {m['secs']}\nX-AppleVM-Message-Version: 1.0\nX-AppleVM-Duration: {m['secs']}\n\n")
        text = head.replace("\n", "\r\n")
        if not self.fault("noaudio"):
            text += part.replace("\n", "\r\n") + body
        return (text + f"\r\n--{bound}--\r\n").encode()


def hear(m):
    # The real server takes \UNHEARD away itself when \Seen is set.
    m["flags"] = [f for f in m["flags"] if f != "\\UNHEARD"] + (["\\Seen"] if "\\Seen" not in m["flags"] else [])


def md5(data):
    return hashlib.md5(data).digest()


class Session(socketserver.StreamRequestHandler):
    """One IMAP connection (RFC 3501), answering the way Courier-IMAP does."""

    def say(self, line):
        slow = self.telus.fault("slow")
        if slow:
            time.sleep(float(slow) / 1000)
        self.telus.wire.append("S: " + line)
        self.wfile.write(line.encode() + b"\r\n")

    def line(self):
        raw = self.rfile.readline()
        if not raw:
            raise ConnectionError
        time.sleep(self.telus.rtt / 1000)
        return raw.decode("latin-1").rstrip("\r\n")

    def handle(self):
        self.telus = t = self.server.telus
        t.wire = []
        self.host, self.read_only, self.uids = t.host, True, None
        try:
            if t.fault("refuse"):
                return
            time.sleep(t.rtt / 1000)
            if t.fault("busy"):
                return self.say("* BYE Too many connections, try again later.")
            self.say(f"* OK [CAPABILITY {CAPS}] Courier-IMAP ready. Copyright 1998-2010 Double Precision, Inc.  See COPYING for distribution information.")
            while self.one(self.line()):
                self.wfile.flush()
        except (ConnectionError, OSError):
            pass

    def one(self, raw):
        t = self.telus
        tag, _, command = raw.partition(" ")
        t.wire.append("C: " + raw)
        upper = command.upper()
        for name in ("drop", "stall", "no"):
            start = t.fault(name)
            if start and upper.startswith(start.upper()):
                if name == "drop":
                    return False
                if name == "no":
                    self.say(f"{tag} NO Error in IMAP command")
                    return True
                while self.rfile.readline():
                    pass
                return False
        return self.answer(tag, command, upper)

    def answer(self, tag, command, upper):
        t = self.telus
        if upper == "CAPABILITY":
            self.say("* CAPABILITY " + CAPS + ("STARTTLS " if t.fault("starttls") else ""))
            self.say(f"{tag} OK CAPABILITY completed")
        elif upper == "LOGOUT":
            self.say("* BYE Courier-IMAP server shutting down")
            self.say(f"{tag} OK LOGOUT completed")
            return False
        elif upper == "NOOP":
            self.say(f"{tag} OK NOOP completed")
        elif upper == "AUTHENTICATE DIGEST-MD5" and self.uids is None:
            self.login(tag)
        elif self.uids is None:
            self.say(f"{tag} NO Error in IMAP command received by server.")
        elif upper == "NAMESPACE":
            self.say('* NAMESPACE (("" ".")) NIL (("#shared." ".")("shared." "."))')
            self.say(f"{tag} OK NAMESPACE completed.")
        elif upper.startswith("LIST "):
            for flags, box in (("", "Greetings"), ("", "Trash"), ("\\Marked ", "INBOX")):
                self.say(f'* LIST ({flags}\\HasNoChildren) "." "{box}"')
            self.say(f"{tag} OK LIST completed")
        elif upper.startswith("GETQUOTAROOT "):
            self.say('* QUOTAROOT "INBOX" "ROOT"')
            self.say(f'* QUOTA "ROOT" (MESSAGE {len(t.messages)} {t.limit})')
            self.say(f"{tag} OK GETQUOTAROOT Ok.")
        elif re.fullmatch(r'(SELECT|EXAMINE) "?INBOX"?', upper):
            self.select(tag, upper.startswith("EXAMINE"))
        elif upper.startswith("UID SEARCH "):
            wanted = re.search(r" UID ([\d:*,]+)$", upper)
            self.say("* SEARCH " + " ".join(str(u) for _, u, _ in self.listed(wanted[1] if wanted else "1:*")))
            self.say(f"{tag} OK SEARCH done.")
        elif upper.startswith("UID FETCH "):
            return self.fetch(tag, *command.split(" ", 3)[2:])
        elif upper.startswith("UID STORE ") and not self.read_only:
            self.store(tag, upper)
        elif (upper == "EXPUNGE" or upper.startswith("UID EXPUNGE ")) and not self.read_only:
            self.expunge(tag, upper[12:] if upper.startswith("UID") else "1:*")
        else:
            self.say(f"{tag} NO Error in IMAP command received by server.")
        return True

    def login(self, tag):
        """RFC 2831 DIGEST-MD5 with algorithm md5-sess and an empty realm, as the real server offers it."""
        t = self.telus
        nonce = secrets.token_hex(16)
        self.say("+ " + base64.b64encode(f'realm="",nonce="{nonce}",algorithm=md5-sess,qop="auth",charset=utf-8'.encode()).decode())
        self.wfile.flush()
        sent = dict((k, a or b) for k, a, b in re.findall(r'([\w-]+)=(?:"([^"]*)"|([^,]*))', base64.b64decode(self.line()).decode()))
        # The server name in the answer says which of the two servers the app believes it talks to.
        self.host = next((h for h in HOSTS if h in sent.get("digest-uri", "")), t.host)
        a1 = md5(f"{sent.get('username')}:{sent.get('realm', '')}:{t.password}".encode()) + f":{nonce}:{sent.get('cnonce')}".encode()

        def response(prefix):
            a2 = md5(f"{prefix}:{sent.get('digest-uri')}".encode()).hex()
            return md5(f"{md5(a1).hex()}:{nonce}:{sent.get('nc')}:{sent.get('cnonce')}:auth:{a2}".encode()).hex()

        if t.fault("login") or sent.get("username") != USER or sent.get("response") != response("AUTHENTICATE"):
            return self.say(f"{tag} NO Login failed.")
        self.say("+ " + base64.b64encode(("rspauth=" + response("")).encode()).decode())
        self.wfile.flush()
        self.line()
        self.uids = []
        self.say(f"{tag} OK LOGIN Ok.")
        # The real server sends this stray line with the first answer after the login.
        self.stray = True

    def select(self, tag, read_only):
        t = self.telus
        self.read_only = read_only
        self.uids = [m for m in t.messages if m.get("listed", 0) <= time.time()]
        if self.__dict__.pop("stray", False):
            self.say("* NO Error in IMAP command received by server.")
        self.say("* FLAGS (\\Draft \\Answered \\Flagged \\Deleted \\Seen \\Recent)")
        self.say("* OK [PERMANENTFLAGS ()] No permanent flags permitted" if read_only
                 else "* OK [PERMANENTFLAGS (\\Draft \\Answered \\Flagged \\Deleted \\Seen)] Limited")
        self.say(f"* {len(self.uids)} EXISTS")
        self.say(f"* {sum('\\Recent' in m['flags'] for m in self.uids)} RECENT")
        self.say(f"* OK [UIDVALIDITY {t.validity[self.host]}] Ok")
        self.say('* OK [MYRIGHTS "acdilrsw"] ACL')
        self.say(f"{tag} OK [READ-{'ONLY' if read_only else 'WRITE'}] Ok")

    def listed(self, uid_set):
        """(sequence number, uid, message) of the messages a UID set names."""
        found = []
        rows = [(i, m["uid"][self.host], m) for i, m in enumerate(self.uids, 1)]
        top = max([u for _, u, _ in rows], default=0)
        for part in uid_set.split(","):
            low, _, high = part.replace("*", str(top)).partition(":")
            low, high = int(low), int(high or low)
            found += [r for r in rows if min(low, high) <= r[1] <= max(low, high) and r not in found]
        return found

    @staticmethod
    def flags(m):
        return "FLAGS (" + " ".join(f for f in ORDER if f in m["flags"]) + ")"

    def fetch(self, tag, uid_set, items):
        t = self.telus
        for sequence, uid, m in self.listed(uid_set):
            out, literal = [f"UID {uid}"], None
            for item in re.findall(r"BODY(?:\.PEEK)?\[[^\]]*\]|[A-Z0-9.]+", items.upper().strip("()")):
                if item == "FLAGS":
                    out.append(self.flags(m))
                elif item == "INTERNALDATE":
                    out.append('INTERNALDATE "' + time.strftime("%d-%b-%Y %H:%M:%S +0000", time.gmtime(m["at"])) + '"')
                elif item == "RFC822.SIZE":
                    out.append("RFC822.SIZE 1836")  # Wrong on the real server too.
                elif item.startswith("BODY"):
                    mail = t.mail(m)
                    names = re.search(r"HEADER\.FIELDS \(([^)]*)\)", item)
                    if names:
                        wanted = names[1].split()
                        head = re.sub(r"\r\n[ \t]", "\0", mail.split(b"\r\n\r\n")[0].decode()).split("\r\n")
                        mail = ("\r\n".join(h.replace("\0", "\r\n ") for h in head if h.split(":")[0].upper() in wanted) + "\r\n\r\n").encode()
                        out.append("BODY[HEADER.FIELDS (" + " ".join(f'"{n}"' for n in wanted) + ")]")
                    else:
                        out.append("BODY[]")
                    if ".PEEK" not in item:
                        hear(m)
                    literal = mail
            line = f"* {sequence} FETCH ({' '.join(out)}"
            if literal is None:
                self.say(line + ")")
                continue
            self.say(line + " {%d}" % len(literal))
            cut = t.fault("cut")
            if cut:
                self.wfile.write(literal[:int(cut)])
                self.wfile.flush()
                return False
            self.wfile.write(literal)
            self.say(")")
        self.say(f"{tag} OK FETCH completed.")
        return True

    def store(self, tag, upper):
        parts = re.match(r"UID STORE (\S+) ([+-]?)FLAGS(\.SILENT)? \(([^)]*)\)", upper)
        known = {f.upper(): f for f in ORDER}
        for sequence, uid, m in self.listed(parts[1]):
            for flag in (known.get(f, f) for f in parts[4].split()):
                if parts[2] == "-":
                    m["flags"] = [f for f in m["flags"] if f != flag]
                elif flag == "\\Seen":
                    hear(m)
                elif flag not in m["flags"]:
                    m["flags"].append(flag)
            if not parts[3]:
                self.say(f"* {sequence} FETCH (UID {uid} {self.flags(m)})")
        self.say(f"{tag} OK STORE completed.")

    def expunge(self, tag, uid_set):
        gone = [r for r in self.listed(uid_set) if "\\Deleted" in r[2]["flags"]]
        for sequence, _, m in reversed(gone):
            self.uids.remove(m)
            if m in self.telus.messages:
                self.telus.messages.remove(m)
            self.say(f"* {sequence} EXPUNGE")
        if gone:
            self.say(f"* {len(self.uids)} EXISTS")
            self.say("* 0 RECENT")
        self.say(f"{tag} OK EXPUNGE completed")


class Control(socketserver.StreamRequestHandler):
    def handle(self):
        try:
            answer = self.server.telus.command(json.loads(self.rfile.readline()))
        except Exception as e:  # noqa: BLE001 - told to the person at the prompt
            answer = f"error: {type(e).__name__}: {e}"
        self.wfile.write((answer or "").encode())


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = daemon_threads = True

    def __init__(self, address, handler, telus):
        self.telus = telus
        super().__init__(address, handler)

    def get_request(self):
        s, a = super().get_request()
        s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        return s, a


class Phone:
    """The emulator's text side. Texts go in through the emulated modem, see vvm_emulator_test.py."""

    def __init__(self, serial, adb="adb"):
        sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
        import vvm_emulator_test as lab
        self.lab, self.emulator = lab, lab.Emulator(serial, adb)
        self.lock = threading.Lock()

    def text(self, body):
        with self.lock:
            for pdu in self.lab.pdus(body):
                self.emulator.inject(pdu)
        print("text to the phone:", body.split(";pw=")[0][:40], flush=True)

    def watch(self, telus):
        """Android gives a test no outgoing texts, so the app's own log line stands for them."""
        while True:
            log = subprocess.Popen(self.emulator.adb + ["logcat", "-T", "1", "-v", "brief", "EsVoicemail:I", "*:S"],
                                   stdout=subprocess.PIPE, text=True, errors="replace")
            for line in log.stdout:
                sent = re.search(r"text handed to telephony: (\w+)", line)
                if sent:
                    telus.on_app_text(sent[1])
            time.sleep(2)

    def prepare(self):
        e = self.emulator
        # The SIM first: carrier id 1404 is TELUS (gid1 5455); see vvm_emulator_test.py for the call number.
        sub = re.search(r"_id=(\d+)", e.shell("su 0 content query --uri content://telephony/siminfo --projection _id"))[1]
        e.shell(f'su 0 service call phone 202 i32 {sub} s16 302220 s16 302220123456789 s16 89014103211118510720 '
                's16 5455 s16 "" s16 TELUS s16 TELUS i32 -1 i32 -1')
        # Both names lead to this machine; 10.0.2.2 is the emulator's name for it.
        e.shell("printf '127.0.0.1 localhost\\n::1 ip6-localhost\\n" + "".join(f"10.0.2.2 {h}\\n" for h in HOSTS) +
                "' > /data/local/tmp/hosts; su 0 chmod 644 /data/local/tmp/hosts; "
                "su 0 chcon u:object_r:system_file:s0 /data/local/tmp/hosts; su 0 mount -o bind /data/local/tmp/hosts /system/etc/hosts")
        e.shell(f"cmd role add-role-holder android.app.role.DIALER {APP}; for p in READ_PHONE_STATE READ_PHONE_NUMBERS SEND_SMS "
                f"RECEIVE_SMS READ_CONTACTS POST_NOTIFICATIONS; do pm grant {APP} android.permission.$p; done")
        time.sleep(12)
        found = e.shell(f"ping -c 1 -W 2 {HOSTS[1]} | head -1; getprop gsm.sim.operator.numeric; "
                        "cmd role get-role-holders android.app.role.DIALER")
        print(found)
        if "10.0.2.2" not in found or APP not in found:
            sys.exit("not prepared: the server names or the phone app role did not take (is this a rooted emulator?)")


def serve(args):
    telus = Telus(args.pack, args.rtt, args.serial)
    telus.port = args.port
    if args.serial:
        telus.phone = Phone(args.serial, args.adb)
        threading.Thread(target=telus.phone.watch, args=(telus,), daemon=True).start()
    control = Server(("127.0.0.1", args.control), Control, telus)
    threading.Thread(target=control.serve_forever, daemon=True).start()
    print(f"mailbox with {len(telus.messages)} messages on port {args.port}, control on {args.control}", flush=True)
    Server((args.bind, args.port), Session, telus).serve_forever()


def ctl(args):
    with socket.create_connection(("127.0.0.1", args.control), 5) as s:
        s.sendall(json.dumps(args.command).encode() + b"\n")
        print(b"".join(iter(lambda: s.recv(65536), b"")).decode())


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="what", required=True)
    s = sub.add_parser("serve")
    s.add_argument("--pack")
    s.add_argument("--port", type=int, default=143)
    s.add_argument("--bind", default="127.0.0.1")
    s.add_argument("--rtt", type=int, default=75, help="round trip in ms, 75 on the real line")
    s.add_argument("--serial")
    r = sub.add_parser("prepare")
    r.add_argument("--serial", default="emulator-5554")
    c = sub.add_parser("ctl")
    c.add_argument("command", nargs="+")
    for x in (s, r):
        x.add_argument("--adb", default="adb")
    for x in (s, c):
        x.add_argument("--control", type=int, default=CONTROL[1])
    args = p.parse_args()
    {"serve": serve, "ctl": ctl, "prepare": lambda a: Phone(a.serial, a.adb).prepare()}[args.what](args)


if __name__ == "__main__":
    main()
