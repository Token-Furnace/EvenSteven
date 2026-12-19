#!/usr/bin/env python3
"""Small self-hosted relay between ONE voip.ms number and the EvenSteven app (issue #42).

Why: voip.ms turns long texts and pictures into MMS and does not deliver MMS over SIP. Its API does, but the API
password controls the whole account (numbers, routing, balance). So that password stays here, and the app gets a
token that can only read and send the messages of its own number.

  relay.py CONFIG.json      {"api_username_file": "...", "api_password_file": "...", "db": "relay.db",
                             "lines": [{"did": "2265550100", "token_sha256": "..."}],
                             "bind": "127.0.0.1", "port": 8790, "tls_cert": "...", "tls_key": "..."}
  relay.py --new-token      prints a token (for the app) and its sha256 (for the config)

The host's address must be on the voip.ms API allowlist. Without tls_cert it only listens on loopback.
Nothing is logged except method, path kind and result code.

  GET  /v1/messages?after=CURSOR   new messages and status changes of this number
  GET  /v1/media/ID/N              attachment N of message ID
  POST /v1/messages                {"ref", "to", "text", "media": [{"type", "data"(base64)}]}; repeating a ref is safe
"""
import base64, calendar, hashlib, hmac, json, mimetypes, re, secrets, sqlite3, ssl, sys, threading, time
import urllib.parse, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

API = "https://voip.ms/api/v1/rest.php"
POLL_SECONDS, PAGE, FIRST_DAYS, UNKNOWN_AFTER = 15, 50, 7, 300
MAX_TEXT, MAX_MEDIA, MAX_MEDIA_BYTES = 2048, 3, 1_200_000
MAX_BODY = MAX_MEDIA_BYTES * 4 // 3 + 20_000
IMAGES = {"image/jpeg", "image/png", "image/gif"}


class ProviderDown(Exception):
    """No usable answer: the request may or may not have had an effect."""


def voipms_api(username, password):
    def call(method, **kw):
        boundary = secrets.token_hex(16)
        fields = dict(kw, api_username=username, api_password=password, method=method)
        body = b"".join(f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode()
                        for k, v in fields.items()) + f"--{boundary}--\r\n".encode()
        request = urllib.request.Request(API, body, {"Content-Type": f"multipart/form-data; boundary={boundary}"})
        try:
            with urllib.request.urlopen(request, timeout=40) as answer:
                return json.load(answer)
        except (OSError, ValueError) as error:
            raise ProviderDown(type(error).__name__) from None   # never str(error): it could carry the request
    return call


def fetch_media(url):
    parts = urllib.parse.urlsplit(url)
    if parts.scheme != "https" or not (parts.hostname == "voip.ms" or (parts.hostname or "").endswith(".voip.ms")):
        raise ProviderDown("media_host")
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "EvenSteven-relay/1"}), timeout=30) as r:
            return r.read(8_000_000)
    except OSError as error:
        raise ProviderDown(type(error).__name__) from None


def utc(text):
    return calendar.timegm(time.strptime(text, "%Y-%m-%d %H:%M:%S"))


def media_urls(row):
    listed = row.get("media") if isinstance(row.get("media"), list) else []
    return [u for u in listed or [row.get(f"col_media{n}") for n in (1, 2, 3)] if u]


def carrier_state(row):
    """voip.ms' own words. Only an explicit handset receipt counts as delivered. "undelivered" is not a failure: voip.ms
    shows it first and changes it to delivered up to minutes later, so offering a retry then would send a second copy."""
    return "delivered" if "delivered to handset" in (row.get("carrier_status") or "").lower() else "accepted"


class Relay:
    """All state and voip.ms traffic of the configured numbers. `api(method, **params)` returns the decoded answer."""

    def __init__(self, db, api, media=fetch_media, clock=time.time):
        self.api, self.media, self.clock, self.lock, self.polled = api, media, clock, threading.RLock(), {}
        self.db = sqlite3.connect(db, check_same_thread=False, isolation_level=None)
        self.db.executescript("""
          CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v TEXT);
          CREATE TABLE IF NOT EXISTS incoming(did TEXT, id TEXT, row TEXT, PRIMARY KEY(did, id));
          CREATE TABLE IF NOT EXISTS outbox(did TEXT, ref TEXT, digest TEXT, peer TEXT, text TEXT, media INT, started REAL,
            state TEXT, provider_id TEXT, PRIMARY KEY(did, ref));
          CREATE TABLE IF NOT EXISTS events(seq INTEGER PRIMARY KEY AUTOINCREMENT, did TEXT, kind TEXT, key TEXT, state TEXT);
        """)
        self.db.execute("INSERT OR IGNORE INTO meta VALUES('epoch', ?)", (secrets.token_hex(4),))
        self.epoch = self.db.execute("SELECT v FROM meta WHERE k='epoch'").fetchone()[0]

    def listed(self, method, did, since, **extra):
        day = lambda t: time.strftime("%Y-%m-%d", time.gmtime(t))
        answer = self.api(method, did=did, timezone="0", limit="500", **extra, **{"from": day(since - 86400), "to": day(self.clock() + 86400)})
        status = answer.get("status") or ""
        if status.startswith("no_"):
            return []
        if status != "success":
            raise ProviderDown("api_" + re.sub(r"[^a-z_]", "", status)[:40])
        return answer.get("sms") or answer.get("mms") or []

    def rows(self, did, since):
        """MMS rows only: what voip.ms also gives to SIP is not among them. getMMS loses emoji, getSMS has the exact text."""
        rows = self.listed("getMMS", did, since)
        known = "SELECT 1 FROM incoming WHERE did=? AND id=? UNION SELECT 1 FROM outbox WHERE did=? AND provider_id=?"
        if any(not self.db.execute(known, (did, str(r["id"])) * 2).fetchone() for r in rows):
            exact = {(str(r["id"]), r["date"]): r.get("message") for r in self.listed("getSMS", did, since, all_messages="1")}
            rows = [dict(r, message=exact.get((str(r["id"]), r["date"])) or r.get("message")) for r in rows]
        return rows

    def poll(self, did, force=False):
        """Copy what voip.ms has into our own ordered event list. Overlapping ranges are harmless."""
        now = self.clock()
        if not force and now - self.polled.get(did, 0) < POLL_SECONDS:
            return
        saved = self.db.execute("SELECT v FROM meta WHERE k=?", ("polled" + did,)).fetchone()
        rows = self.rows(did, float(saved[0]) if saved else now - FIRST_DAYS * 86400)
        self.db.execute("BEGIN")
        try:
            for row in sorted(rows, key=lambda r: (r["date"], int(r["id"]))):
                if str(row.get("type")) == "1":
                    keep = {"peer": str(row["contact"]), "time": utc(row["date"]), "text": row.get("message") or "", "media": media_urls(row)}
                    if self.db.execute("INSERT OR IGNORE INTO incoming VALUES(?,?,?)", (did, str(row["id"]), json.dumps(keep))).rowcount:
                        self.event(did, "in", str(row["id"]), "")
                else:
                    self.match(did, row)
            for ref, in self.db.execute("SELECT ref FROM outbox WHERE did=? AND state='pending' AND started<?", (did, now - UNKNOWN_AFTER)).fetchall():
                self.state(did, ref, "unknown")
            self.db.execute("INSERT OR REPLACE INTO meta VALUES(?,?)", ("polled" + did, str(now)))
            self.db.execute("COMMIT")
        except BaseException:
            self.db.execute("ROLLBACK")
            raise
        self.polled[did] = now

    def match(self, did, row):
        """An outgoing row belongs to a ref by its id, or, when the send had no answer, by being the same message."""
        pid = str(row["id"])
        found = self.db.execute("SELECT ref, state FROM outbox WHERE did=? AND provider_id=?", (did, pid)).fetchone()
        if not found:
            found = self.db.execute(
                "SELECT ref, state FROM outbox WHERE did=? AND provider_id='' AND state IN ('pending','unknown') AND peer=? AND text=? AND media=?"
                " AND started<=? ORDER BY started LIMIT 1",
                (did, str(row["contact"])[-10:], row.get("message") or "", len(media_urls(row)), utc(row["date"]) + 60)).fetchone()
            if found:
                self.db.execute("UPDATE outbox SET provider_id=? WHERE did=? AND ref=?", (pid, did, found[0]))
        if found and found[1] not in ("delivered", carrier_state(row)):
            self.state(did, found[0], carrier_state(row))

    def event(self, did, kind, key, state):
        self.db.execute("INSERT INTO events(did, kind, key, state) VALUES(?,?,?,?)", (did, kind, key, state))

    def state(self, did, ref, state, provider_id=None):
        self.db.execute("UPDATE outbox SET state=?, provider_id=COALESCE(?, provider_id) WHERE did=? AND ref=?", (state, provider_id, did, ref))
        self.event(did, "out", ref, state)

    def messages(self, did, after):
        with self.lock:
            self.poll(did)
            epoch, _, seq = after.partition("-")
            seq = int(seq) if epoch == self.epoch and seq.isdigit() else 0
            events = self.db.execute("SELECT seq, kind, key, state FROM events WHERE did=? AND seq>? ORDER BY seq LIMIT ?", (did, seq, PAGE + 1)).fetchall()
            messages, statuses = [], []
            for seq, kind, key, state in events[:PAGE]:
                if kind == "out":
                    statuses.append({"ref": key, "status": state})
                    continue
                row = json.loads(self.db.execute("SELECT row FROM incoming WHERE did=? AND id=?", (did, key)).fetchone()[0])
                row["media"] = [{"ref": f"{key}/{n}", "type": mimetypes.guess_type(urllib.parse.urlsplit(u).path)[0] or "application/octet-stream"}
                                for n, u in enumerate(row["media"])]
                messages.append(dict(row, id=key))
            return {"messages": messages, "statuses": statuses, "cursor": f"{self.epoch}-{seq}", "more": len(events) > PAGE}

    def attachment(self, did, key, n):
        with self.lock:
            row = self.db.execute("SELECT row FROM incoming WHERE did=? AND id=?", (did, key)).fetchone()
        urls = json.loads(row[0])["media"] if row else []
        return self.media(urls[n]) if n < len(urls) else None

    def send(self, did, ref, to, text, media):
        """Returns (http code, answer). A ref is sent at most once unless voip.ms refused it."""
        peer = to[1:] if len(to) == 11 and to[0] == "1" else to
        sizes = [len(base64.b64decode(m["data"], validate=True)) for m in media]
        if not re.fullmatch(r"[\w.:-]{8,80}", ref) or not re.fullmatch(r"[2-9]\d{2}[2-9]\d{6}", peer):
            return 400, {"error": "bad_request"}
        if not (text or media) or len(text) > MAX_TEXT or len(media) > MAX_MEDIA or sum(sizes) > MAX_MEDIA_BYTES or any(m["type"] not in IMAGES for m in media):
            return 422, {"error": "too_large_or_unsupported"}
        digest = hashlib.sha256(json.dumps([peer, text, media], sort_keys=True).encode()).hexdigest()
        with self.lock:
            old = self.db.execute("SELECT digest, state FROM outbox WHERE did=? AND ref=?", (did, ref)).fetchone()
            if old and old[0] != digest:
                return 409, {"error": "ref_reused"}
            if old and old[1] != "refused":
                if old[1] == "pending":
                    self.poll(did, force=True)
                return 200, {"status": self.db.execute("SELECT state FROM outbox WHERE did=? AND ref=?", (did, ref)).fetchone()[0]}
            self.db.execute("INSERT OR REPLACE INTO outbox VALUES(?,?,?,?,?,?,?,'pending','')", (did, ref, digest, peer, text, len(media), self.clock()))
            files = {f"media{n + 1}": f"data:{m['type']};base64,{m['data']}" for n, m in enumerate(media)}
            try:
                answer = self.api("sendMMS", did=did, dst=peer, message=text, **files)
            except ProviderDown:
                return 200, {"status": "pending"}
            good = answer.get("status") == "success"
            self.state(did, ref, "accepted" if good else "refused", str(answer.get("mms") or "") if good else "")
            return 200, {"status": "accepted"} if good else {"status": "refused", "reason": re.sub(r"[^a-z_]", "", str(answer.get("status")))[:40]}


def handler(relay, lines):
    class Handler(BaseHTTPRequestHandler):
        server_version, sys_version, timeout = "relay", "", 60

        def log_message(self, *args):
            pass

        def did(self):
            token = (self.headers.get("Authorization") or "").removeprefix("Bearer ")
            seen, found = hashlib.sha256(token.encode()).hexdigest(), None
            for line in lines:
                if hmac.compare_digest(seen, line["token_sha256"]):
                    found = line["did"]
            return found

        def answer(self, code, body, kind="application/json"):
            data = body if isinstance(body, bytes) else json.dumps(body).encode()
            print(time.strftime("%H:%M:%SZ", time.gmtime()), self.command, self.path.split("?")[0].split("/")[2:3], code, flush=True)
            self.send_response(code)
            for name, value in (("Content-Type", kind), ("Content-Length", str(len(data))), ("Cache-Control", "no-store")):
                self.send_header(name, value)
            self.end_headers()
            self.wfile.write(data)

        def serve(self, work):
            did = self.did()
            if not did:
                self.close_connection = True
                return self.answer(401, {"error": "unauthorized"})
            try:
                self.answer(*work(did, urllib.parse.urlsplit(self.path)))
            except ProviderDown as error:
                self.answer(502, {"error": str(error)})
            except (ValueError, KeyError, TypeError):
                self.answer(400, {"error": "bad_request"})

        def do_GET(self):
            def work(did, url):
                if url.path == "/v1/messages":
                    return 200, relay.messages(did, dict(urllib.parse.parse_qsl(url.query)).get("after", ""))
                wanted = re.fullmatch(r"/v1/media/(\d{1,20})/(\d)", url.path)
                data = wanted and relay.attachment(did, wanted[1], int(wanted[2]))
                return (200, data, "application/octet-stream") if data else (404, {"error": "not_found"})
            self.serve(work)

        def do_POST(self):
            def work(did, url):
                size = int(self.headers.get("Content-Length") or 0)
                if url.path != "/v1/messages" or not 0 < size <= MAX_BODY:
                    self.close_connection = True
                    return 413 if size > MAX_BODY else 404, {"error": "not_accepted"}
                m = json.loads(self.rfile.read(size))
                return relay.send(did, m["ref"], m["to"], m.get("text") or "", m.get("media") or [])
            self.serve(work)
    return Handler


def serve(config, api):
    lines = [line for line in config["lines"] if re.fullmatch(r"\d{10}", line["did"]) and re.fullmatch(r"[0-9a-f]{64}", line["token_sha256"])]
    if not lines or len(lines) != len(config["lines"]):
        sys.exit("each line needs a 10-digit did and a token_sha256")
    bind = config.get("bind", "127.0.0.1")
    if bind != "127.0.0.1" and not config.get("tls_cert"):
        sys.exit("refusing to listen beyond loopback without tls_cert")
    server = ThreadingHTTPServer((bind, config.get("port", 8790)), handler(Relay(config["db"], api), lines))
    if config.get("tls_cert"):
        context = ssl.create_default_context(ssl.Purpose.CLIENT_AUTH)
        context.load_cert_chain(config["tls_cert"], config["tls_key"])
        server.socket = context.wrap_socket(server.socket, server_side=True, do_handshake_on_connect=False)
    server.serve_forever()


if __name__ == "__main__":
    if sys.argv[1:] == ["--new-token"]:
        new = secrets.token_urlsafe(32)
        print("token ", new, "\nsha256", hashlib.sha256(new.encode()).hexdigest())
    elif len(sys.argv) == 2:
        settings = json.load(open(sys.argv[1]))
        read = lambda name: open(settings[name]).read().strip()
        serve(settings, voipms_api(read("api_username_file"), read("api_password_file")))
    else:
        sys.exit(__doc__)
