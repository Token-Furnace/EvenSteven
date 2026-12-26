#!/usr/bin/env python3
"""Small self-hosted relay between ONE voip.ms number and the EvenSteven app (issue #42).

Why: voip.ms turns long texts and pictures into MMS and does not deliver MMS over SIP. Its API does, but the API
password controls the whole account (numbers, routing, balance). So that password stays here, and the app gets a
token that can only read and send the messages of its own number.

  relay.py CONFIG.json      {"public_url": "https://...", "db": "relay.db", "lines": [{"did": "2265550100"}],
                             "api_username_file": "...", "api_password_file": "...",
                             "bind": "127.0.0.1", "port": 8790, "tls_cert": "...", "tls_key": "..."}
  manage.py                  pairs the phone and switches the number's alert on and off

New messages come from voip.ms' own alert (SMS/MMS webhook): that needs no API login. Without the two api_ files the
relay only receives. The login is for sending and for catching up on alerts that were missed while the relay was off;
then the host's address must be on the voip.ms API allowlist. Without tls_cert it only listens on loopback.
Nothing is logged except method, path kind and result code.

  GET  /v1/messages?after=CURSOR   new messages and status changes of this number
  GET  /v1/media/ID/N              attachment N of message ID
  POST /v1/pair                    {"code"}: the one-time code of the QR code becomes this phone's token
  POST /v1/push                    {"endpoint"}: the phone's UnifiedPush address, woken without any content
  POST /hook/SECRET                voip.ms' alert; SECRET is in the private database and in the number's webhook address
  POST /v1/messages                {"ref", "to", "text", "media": [{"type", "data"(base64)}]}; repeating a ref is safe;
                                   "retry": true sends an undelivered one again
"""
import base64, calendar, hashlib, hmac, http.client, ipaddress, json, mimetypes, os, re, secrets, socket, sqlite3, ssl, sys, threading, time
import urllib.parse, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

API = "https://voip.ms/api/v1/rest.php"
POLL_SECONDS, PAGE, FIRST_DAYS, UNKNOWN_AFTER = 15, 50, 7, 300
CATCH_UP_SECONDS, RECEIPT_SECONDS, KEEP_DAYS, PAIR_SECONDS = 300, 900, 60, 600   # with alerts the list is only asked this rarely
MAX_ALERT, MAX_PICTURE, MEDIA_TRIES, MAX_CONNECTIONS = 65_536, 8_000_000, 12, 64
PER_MINUTE = {"unauthorized": 60, "alert": 300, "phone": 600}
WAKE = b"evensteven-messages"
MAX_TEXT, MAX_MEDIA, MAX_MEDIA_BYTES = 2048, 3, 1_200_000
MAX_REASON = 4000   # characters of the provider's own words
MAX_BODY = MAX_MEDIA_BYTES * 4 // 3 + 20_000
IMAGES = {"image/jpeg", "image/png", "image/gif"}


# What a call to another server can fail with. HTTPException (an answer that is not HTTP, or cut off) is not an OSError.
BAD_ANSWER = (OSError, ValueError, http.client.HTTPException)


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
        except BAD_ANSWER as error:
            raise ProviderDown(type(error).__name__) from None   # never str(error): it could carry the request
    return call


def from_voipms(url):
    try:
        parts = urllib.parse.urlsplit(url)
        return parts.scheme == "https" and parts.port in (None, 443) and not parts.username and (
            parts.hostname == "voip.ms" or (parts.hostname or "").endswith(".voip.ms"))
    except (ValueError, AttributeError, TypeError):
        return False


class OnlyVoipms(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, msg, headers, url):
        if not from_voipms(url):
            raise ProviderDown("media_host")
        return super().redirect_request(request, fp, code, msg, headers, url)


def fetch_media(url):
    """These links open without a login, so they are never logged, never in an error text and never sent to the phone."""
    if not from_voipms(url):
        raise ProviderDown("media_host")
    try:
        request = urllib.request.Request(url, headers={"User-Agent": "EvenSteven-relay/1"})
        with urllib.request.build_opener(OnlyVoipms).open(request, timeout=30) as answer:
            data, size = answer.read(MAX_PICTURE + 1), answer.headers.get("Content-Length")
    except BAD_ANSWER as error:
        raise ProviderDown(type(error).__name__) from None
    if not data or len(data) > MAX_PICTURE or size and size != str(len(data)):   # a cut answer must not be kept as the picture
        raise ProviderDown("media_size")
    return data


def utc(text):
    return calendar.timegm(time.strptime(text, "%Y-%m-%d %H:%M:%S"))


def media_urls(row):
    listed = row.get("media") if isinstance(row.get("media"), list) else []
    return [u for u in listed or [row.get(f"col_media{n}") for n in (1, 2, 3)] if u]


# The words of voip.ms' list and of its alerts that say a message did not arrive.
FAILED = re.compile(r"\b(undelivered|undeliverable|failed|failure|rejected|expired)\b")


def carrier_state(row):
    """voip.ms' own words. Only an explicit handset receipt counts as delivered. "undelivered" is not a failure yet: voip.ms
    shows it first and changes it to delivered up to minutes later, so offering a retry then would send a second copy. It is
    "unknown" until RECEIPT_SECONDS after the send; see poll()."""
    if "delivered to handset" in (row.get("carrier_status") or "").lower():
        return "delivered"
    return "unknown" if failure_reason(row) else "accepted"


def carrier_reason(text):
    """The provider's own words for the phone's screen, unchanged; only absurdly long ones are cut. Never log them."""
    return str(text or "")[:MAX_REASON]


def failure_reason(row):
    """Why a listed message did not arrive, or "" when the list does not say that."""
    text = carrier_reason(row.get("carrier_status"))
    return text if FAILED.search(text.lower()) else ""


def final_state(message):
    """(state, reason) of the one recipient in a message.finalized alert. A word that names neither a delivery nor a failure
    ("delivery_unconfirmed") is no evidence: "unknown". When a failure is shown is up to settle()."""
    to, = message["to"]
    word = " ".join(carrier_reason(to["status"]).lower().replace("_", " ").split())
    if word == "delivered":
        return "delivered", ""
    if not FAILED.search(word):
        return "unknown", ""
    errors = message.get("errors")
    error = errors[0] if isinstance(errors, list) and errors and isinstance(errors[0], dict) else {}
    return "undelivered", carrier_reason(error.get("detail") or error.get("title") or to["status"])


def told(state, reason):
    """What the phone is told. An undelivered message is "refused" there, which every app version shows as failed; only we keep
    the two apart, because a refused message never left and an undelivered one did."""
    said = {"status": "refused" if state == "undelivered" else state}
    return dict(said, reason=reason) if reason and said["status"] in ("refused", "unknown") else said


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def wake_phone(endpoint):
    """A fixed word and nothing else, so the push service learns no number, name or text. Only public addresses: a paired
    phone must not be able to make the relay call into the home network."""
    parts = urllib.parse.urlsplit(endpoint)
    if parts.scheme != "https" or not all(ipaddress.ip_address(a[4][0]).is_global for a in socket.getaddrinfo(parts.hostname, parts.port or 443)):
        raise ValueError("push_address")
    request = urllib.request.Request(endpoint, WAKE, {"TTL": "86400", "Urgency": "high", "Content-Type": "application/octet-stream"})
    with urllib.request.build_opener(NoRedirect).open(request, timeout=15):
        pass


def sha(text):
    return hashlib.sha256(text.encode()).hexdigest()


class Relay:
    """All state and voip.ms traffic of the configured numbers. `api(method, **params)` returns the decoded answer."""

    def __init__(self, db, api, media=fetch_media, clock=time.time, all_texts=(), wake=wake_phone):
        """`api` is None when the relay has no login. `all_texts`: numbers whose short texts come this way too, because
        voip.ms does not give them to SIP; for every other number a short text would appear twice."""
        self.api, self.media, self.clock, self.lock, self.polled = api, media, clock, threading.RLock(), {}
        self.all_texts, self.work, self.wake, self.pause = set(all_texts), threading.Event(), wake, time.sleep
        self.db = sqlite3.connect(db, check_same_thread=False, isolation_level=None)
        self.db.executescript("""
          CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v TEXT);
          CREATE TABLE IF NOT EXISTS incoming(did TEXT, id TEXT, row TEXT, PRIMARY KEY(did, id));
          CREATE TABLE IF NOT EXISTS outbox(did TEXT, ref TEXT, digest TEXT, peer TEXT, text TEXT, media INT, started REAL,
            state TEXT, provider_id TEXT, PRIMARY KEY(did, ref));
          CREATE TABLE IF NOT EXISTS pictures(did TEXT, id TEXT, n INT, url TEXT, data BLOB, tries INT, due REAL, PRIMARY KEY(did, id, n));
          CREATE TABLE IF NOT EXISTS phones(did TEXT PRIMARY KEY, token TEXT, push TEXT DEFAULT '', woken INT DEFAULT 0, tries INT DEFAULT 0, due REAL DEFAULT 0);
          CREATE TABLE IF NOT EXISTS finals(did TEXT, id TEXT, state TEXT, reason TEXT, time REAL, PRIMARY KEY(did, id));
          -- Beside `outbox`, whose columns stay as they were, so that the previous relay still works on this database.
          -- `reasons`: why the try that began at `started` did not arrive. An "unknown" message with a reason may still change.
          -- `tries`: voip.ms' ids of earlier tries of a message that was sent again.
          CREATE TABLE IF NOT EXISTS reasons(did TEXT, ref TEXT, started REAL, reason TEXT, PRIMARY KEY(did, ref));
          CREATE TABLE IF NOT EXISTS tries(did TEXT, id TEXT, time REAL, PRIMARY KEY(did, id));
          CREATE VIEW IF NOT EXISTS sent AS SELECT o.*, COALESCE(r.reason, '') AS reason FROM outbox o
            LEFT JOIN reasons r ON r.did=o.did AND r.ref=o.ref AND r.started=o.started;
          CREATE TABLE IF NOT EXISTS events(seq INTEGER PRIMARY KEY AUTOINCREMENT, did TEXT, kind TEXT, key TEXT, state TEXT);
        """)
        self.db.execute("INSERT OR IGNORE INTO meta VALUES('epoch', ?)", (secrets.token_hex(4),))
        # Alerts have a connection of their own: `lock` is held while voip.ms answers a send or a list, and an alert must not wait for that.
        own = db != ":memory:"
        self.inbox = sqlite3.connect(db, check_same_thread=False, isolation_level=None) if own else self.db
        self.inbox_lock = threading.Lock() if own else self.lock
        self.epoch = self.db.execute("SELECT v FROM meta WHERE k='epoch'").fetchone()[0]

    def hook_secret(self, did):
        self.db.execute("INSERT OR IGNORE INTO meta VALUES(?, ?)", ("hook" + did, secrets.token_urlsafe(32)))
        return self.db.execute("SELECT v FROM meta WHERE k=?", ("hook" + did,)).fetchone()[0]

    def pairing_code(self, did):
        code = secrets.token_urlsafe(24)
        self.db.execute("INSERT OR REPLACE INTO meta VALUES(?,?)", ("pair" + did, json.dumps([sha(code), self.clock() + PAIR_SECONDS])))
        return code

    def pair(self, code):
        """The code works once. The new phone's token replaces the old one; only its hash is kept."""
        with self.lock:
            for key, saved in self.db.execute("SELECT k, v FROM meta WHERE k LIKE 'pair%'").fetchall():
                want, until = json.loads(saved)
                if hmac.compare_digest(want, sha(code)) and self.clock() < until and self.db.execute("DELETE FROM meta WHERE k=? AND v=?", (key, saved)).rowcount:
                    token, did = secrets.token_urlsafe(32), key.removeprefix("pair")
                    self.db.execute("INSERT OR REPLACE INTO phones(did, token) VALUES(?,?)", (did, sha(token)))
                    return {"did": did, "token": token}
        return None

    def unpair(self, did):
        self.db.execute("DELETE FROM phones WHERE did=?", (did,))
        self.db.execute("DELETE FROM meta WHERE k=?", ("pair" + did,))

    def phones(self):
        with self.lock:
            return self.db.execute("SELECT token, did FROM phones").fetchall()

    def push(self, did, endpoint):
        if not isinstance(endpoint, str) or len(endpoint) > 1000 or endpoint and not endpoint.startswith("https://"):
            return 400, {"error": "bad_request"}
        with self.lock:
            self.db.execute("UPDATE phones SET push=?, tries=0, due=0 WHERE did=?", (endpoint, did))
        self.work.set()
        return 200, {"push": bool(endpoint)}

    def wake_phones(self):
        """One wake for everything new, after the pictures are here. A push service that is down is tried again later."""
        new = "(SELECT COALESCE(MAX(seq), 0) FROM events e WHERE e.did=p.did AND (e.kind='in' OR e.state='undelivered'))"
        with self.lock:
            due = self.db.execute(f"SELECT did, push, tries, {new} FROM phones p WHERE push!='' AND due<=? AND woken<{new}", (self.clock(),)).fetchall()
        for did, endpoint, tries, seq in due:
            try:
                self.wake(endpoint)
                change, values = "woken=?, tries=0, due=0", (seq,)
            except BAD_ANSWER as error:
                print("wake", getattr(error, "code", type(error).__name__), flush=True)
                change, values = "tries=?, due=?", (tries + 1, self.clock() + 10 * 2 ** min(tries, 9))
            with self.lock:
                self.db.execute(f"UPDATE phones SET {change} WHERE did=? AND push=?", (*values, did, endpoint))
        return len(due)

    def alert(self, did, body):
        """One alert, already matched to `did` by its secret. voip.ms does not sign alerts, so every field is checked.
        Returns True when there is nothing more to do for voip.ms, also for what we do not want."""
        data = json.loads(body)["data"]
        message = data["payload"]
        if data.get("event_type") == "message.finalized":
            return self.finalized(did, message)
        if data.get("event_type") != "message.received" or did not in [str(t["phone_number"])[-10:] for t in message["to"]]:
            return False
        key, peer, text = str(message["id"]), re.sub(r"^\+?1(?=\d{10}$)", "", str(message["from"]["phone_number"])), message.get("text") or ""
        links = [m["url"] for m in message.get("media") or []]
        if not re.fullmatch(r"\d{1,20}", key) or not re.fullmatch(r"\d{3,15}", peer) or not isinstance(text, str):
            return False
        with self.inbox_lock:
            self.inbox.execute("INSERT OR REPLACE INTO meta VALUES(?, '1')", ("alerted" + did,))
        if message.get("type") != "MMS" and did not in self.all_texts:
            return True
        try:
            sent = calendar.timegm(time.strptime(message["received_at"][:19], "%Y-%m-%dT%H:%M:%S"))
        except (KeyError, TypeError, ValueError):
            sent = 0
        now = self.clock()
        with self.inbox_lock:
            self.inbox.execute("BEGIN IMMEDIATE")
            try:
                self.incoming(self.inbox, did, key, {"peer": peer, "time": int(sent if now - 7 * 86400 < sent < now + 60 else now), "text": text,
                                         "media": [u for u in links[:10] if from_voipms(u)]})
                self.inbox.execute("COMMIT")
            except BaseException:
                self.inbox.execute("ROLLBACK")
                raise
        self.work.set()
        return True

    def finalized(self, did, message):
        """The outcome of a message this number sent. Stored before it is acknowledged, also when the message is not known (yet):
        the alert can be faster than voip.ms' answer to the send."""
        key = str(message["id"])
        if str(message["from"]["phone_number"])[-10:] != did or not re.fullmatch(r"\d{1,20}", key):
            return False
        state, reason = final_state(message)
        with self.inbox_lock:
            self.inbox.execute("BEGIN IMMEDIATE")
            try:   # a handset receipt is proof: no later alert takes it back
                self.inbox.execute("INSERT INTO finals VALUES(?,?,?,?,?) ON CONFLICT DO UPDATE SET state=excluded.state, reason=excluded.reason"
                                   " WHERE state!='delivered' AND excluded.state!='unknown'", (did, key, state, reason, self.clock()))
                self.settle(self.inbox, did, key)
                self.inbox.execute("COMMIT")
            except BaseException:
                self.inbox.execute("ROLLBACK")
                raise
        self.work.set()
        return True

    def settle(self, db, did, pid):
        """Apply a stored outcome to its message, once. A failure follows the same rule as in the list: "unknown" with the reason,
        and no retry, until RECEIPT_SECONDS after the send; then poll() makes it a failure. We have no proof that voip.ms never
        corrects an alert. An outcome without a verdict only settles a message that voip.ms has not accepted yet."""
        final = db.execute("SELECT state, reason FROM finals WHERE did=? AND id=?", (did, pid)).fetchone()
        found = final and db.execute("SELECT ref, state, reason, started FROM sent WHERE did=? AND provider_id=?", (did, pid)).fetchone()
        if not found or found[1] in ("delivered", final[0]) or final[0] == "unknown" and found[1] != "pending":
            return
        state = "unknown" if final[0] == "undelivered" and self.clock() - found[3] <= RECEIPT_SECONDS else final[0]
        if (state, final[1]) != found[1:3]:
            self.state(did, found[0], state, reason=final[1], db=db)

    def incoming(self, db, did, key, keep):
        """voip.ms gives a message the same id in the alert and in the list, so each is stored once whatever comes first."""
        if db.execute("INSERT OR IGNORE INTO incoming VALUES(?,?,?)", (did, key, json.dumps(keep))).rowcount:
            self.event(did, "in", key, "", db)
        for n, url in enumerate(keep["media"]):   # a later link replaces one that may have expired
            db.execute("INSERT INTO pictures VALUES(?,?,?,?,NULL,0,0) ON CONFLICT DO UPDATE SET url=excluded.url WHERE data IS NULL", (did, key, n, url))

    def download(self):
        """Fetch waiting pictures at once: nobody promises how long a link lives. Returns how many are still missing."""
        with self.lock:
            due = self.db.execute("SELECT did, id, n FROM pictures WHERE data IS NULL AND tries<? AND due<=?", (MEDIA_TRIES, self.clock())).fetchall()
        for did, key, n in due:
            try:
                self.attachment(did, key, n)
            except ProviderDown:
                pass
        with self.lock:
            return self.db.execute("SELECT COUNT(*) FROM pictures WHERE data IS NULL AND tries<?", (MEDIA_TRIES,)).fetchone()[0]

    def forget_old(self):
        old = self.clock() - KEEP_DAYS * 86400
        with self.lock:
            self.db.execute("DELETE FROM pictures WHERE EXISTS (SELECT 1 FROM incoming i WHERE i.did=pictures.did AND i.id=pictures.id AND json_extract(i.row,'$.time')<?)", (old,))
            self.db.execute("DELETE FROM incoming WHERE json_extract(row,'$.time')<?", (old,))
            self.db.execute("DELETE FROM outbox WHERE started<?", (old,))
            self.db.execute("DELETE FROM reasons WHERE started<?", (old,))
            self.db.execute("DELETE FROM finals WHERE time<?", (old,))
            self.db.execute("DELETE FROM tries WHERE time<?", (old,))
            self.db.execute("DELETE FROM events WHERE kind='in' AND NOT EXISTS (SELECT 1 FROM incoming i WHERE i.did=events.did AND i.id=events.key)")
            self.db.execute("DELETE FROM events WHERE kind='out' AND NOT EXISTS (SELECT 1 FROM outbox o WHERE o.did=events.did AND o.ref=events.key)")

    def run(self, dids):
        """Background: pictures as soon as an alert came, the list at the start and then rarely, so an outage loses nothing.
        Nothing may end this thread: without it there are no pictures, no wakes and no catching up, and nobody would notice."""
        self.caught_up = 0
        while True:
            waiting = 1
            try:
                waiting = self.round(dids)
            except Exception as error:
                print("background", type(error).__name__, flush=True)
            self.work.wait(5 if waiting else 30)
            self.work.clear()

    def round(self, dids):
        if self.clock() - self.caught_up >= CATCH_UP_SECONDS:
            self.caught_up = self.clock()
            for did in dids if self.api else ():
                try:
                    with self.lock:
                        self.poll(did, force=True)
                except Exception as error:
                    print("catch_up", type(error).__name__, flush=True)
                    self.caught_up = self.clock() - CATCH_UP_SECONDS + 30
            self.forget_old()
        return self.download() + self.wake_phones()

    def listed(self, method, did, since, **extra):
        day = lambda t: time.strftime("%Y-%m-%d", time.gmtime(t))
        span = {"from": day(since - 86400), "to": day(self.clock() + 86400)}
        for again in (2, 4, 0):   # voip.ms sometimes answers a list with nothing at all; the same question works a moment later
            try:
                answer = self.api(method, did=did, timezone="0", limit="500", **extra, **span)
                break
            except ProviderDown:
                if not again:
                    raise
                self.pause(again)
        status = answer.get("status") or ""
        if status.startswith("no_"):
            return []
        if status != "success":
            raise ProviderDown("api_" + re.sub(r"[^a-z_]", "", status)[:40])
        return answer.get("sms") or answer.get("mms") or []

    def rows(self, did, since):
        """MMS rows only: what voip.ms also gives to SIP is not among them. getMMS loses emoji, getSMS has the exact text."""
        if did in self.all_texts:
            return self.listed("getSMS", did, since, all_messages="1")
        rows = self.listed("getMMS", did, since)
        known = "SELECT 1 FROM incoming WHERE did=? AND id=? UNION SELECT 1 FROM outbox WHERE did=? AND provider_id=?" \
                " UNION SELECT 1 FROM tries WHERE did=? AND id=?"
        if any(not self.db.execute(known, (did, str(r["id"])) * 3).fetchone() for r in rows):
            exact = {(str(r["id"]), r["date"]): r.get("message") for r in self.listed("getSMS", did, since, all_messages="1")}
            rows = [dict(r, message=exact.get((str(r["id"]), r["date"])) or r.get("message")) for r in rows]
        return rows

    def poll(self, did, force=False):
        """Copy what voip.ms has into our own ordered event list. Overlapping ranges are harmless."""
        now = self.clock()
        if not self.api:
            return
        if not force:
            alerted = self.db.execute("SELECT 1 FROM meta WHERE k=?", ("alerted" + did,)).fetchone()
            receipt = self.db.execute("SELECT 1 FROM sent WHERE did=? AND (state IN ('pending','accepted') OR state='unknown' AND reason!='') AND started>?", (did, now - RECEIPT_SECONDS)).fetchone()
            if now - self.polled.get(did, 0) < (CATCH_UP_SECONDS if alerted and not receipt else POLL_SECONDS):
                return
        saved = self.db.execute("SELECT v FROM meta WHERE k=?", ("polled" + did,)).fetchone()
        # Back to the oldest message still called undelivered: its correction must be seen before it counts as failed.
        doubted = self.db.execute("SELECT MIN(started) FROM sent WHERE did=? AND state='unknown' AND reason!=''", (did,)).fetchone()[0]
        rows = self.rows(did, min(float(saved[0]) if saved else now - FIRST_DAYS * 86400, doubted or now))
        self.db.execute("BEGIN IMMEDIATE")
        try:
            for row in sorted(rows, key=lambda r: (r["date"], int(r["id"]))):
                if str(row.get("type")) == "1":
                    keep = {"peer": str(row["contact"]), "time": utc(row["date"]), "text": row.get("message") or "", "media": media_urls(row)}
                    self.incoming(self.db, did, str(row["id"]), keep)
                else:
                    self.match(did, row)
            for ref, in self.db.execute("SELECT ref FROM outbox WHERE did=? AND state='pending' AND started<?", (did, now - UNKNOWN_AFTER)).fetchall():
                self.state(did, ref, "unknown")
            for ref, reason in self.db.execute("SELECT ref, reason FROM sent WHERE did=? AND state='unknown' AND reason!='' AND started<?",
                                               (did, now - RECEIPT_SECONDS)).fetchall():
                self.state(did, ref, "undelivered", reason=reason)
            self.db.execute("INSERT OR REPLACE INTO meta VALUES(?,?)", ("polled" + did, str(now)))
            self.db.execute("COMMIT")
        except BaseException:
            self.db.execute("ROLLBACK")
            raise
        self.polled[did] = now
        self.work.set()

    def match(self, did, row):
        """An outgoing row belongs to a ref by its id, or, when the send had no answer, by being the same message.
        The row of an earlier try is never the one of the retry, which has the same text."""
        pid = str(row["id"])
        if self.db.execute("SELECT 1 FROM tries WHERE did=? AND id=?", (did, pid)).fetchone():
            return
        found = self.db.execute("SELECT ref, state, reason FROM sent WHERE did=? AND provider_id=?", (did, pid)).fetchone()
        if not found:
            found = self.db.execute(
                "SELECT ref, state, reason FROM sent WHERE did=? AND provider_id='' AND state IN ('pending','unknown') AND peer=? AND text=? AND media=?"
                " AND started<=? ORDER BY started LIMIT 1",
                (did, str(row["contact"])[-10:], row.get("message") or "", len(media_urls(row)), utc(row["date"]) + 60)).fetchone()
            if found:
                self.db.execute("UPDATE outbox SET provider_id=? WHERE did=? AND ref=?", (pid, did, found[0]))
        if not found:
            return
        state, reason = carrier_state(row), failure_reason(row)
        settled = found[1] == "delivered" or found[1] == "undelivered" and state != "delivered"
        # A failure from an alert is newer than "sent" in the list; only a handset receipt takes it back.
        failed = state != "delivered" and self.db.execute("SELECT 1 FROM finals WHERE did=? AND id=? AND state='undelivered'", (did, pid)).fetchone()
        if not settled and not failed and (state, reason) != found[1:]:
            self.state(did, found[0], state, reason=reason)
        self.settle(self.db, did, pid)

    def event(self, did, kind, key, state, db=None):
        (db or self.db).execute("INSERT INTO events(did, kind, key, state) VALUES(?,?,?,?)", (did, kind, key, state))

    def state(self, did, ref, state, provider_id=None, reason="", db=None):
        db = db or self.db
        db.execute("UPDATE outbox SET state=?, provider_id=COALESCE(?, provider_id) WHERE did=? AND ref=?", (state, provider_id, did, ref))
        db.execute("INSERT OR REPLACE INTO reasons SELECT did, ref, started, ? FROM outbox WHERE did=? AND ref=?", (reason, did, ref))
        self.event(did, "out", ref, state, db)

    def messages(self, did, after):
        with self.lock:
            self.poll(did)
            epoch, _, seq = after.partition("-")
            seq = int(seq) if epoch == self.epoch and seq.isdigit() else 0
            events = self.db.execute("SELECT seq, kind, key, state FROM events WHERE did=? AND seq>? ORDER BY seq LIMIT ?", (did, seq, PAGE + 1)).fetchall()
            messages, statuses = [], []
            for seq, kind, key, state in events[:PAGE]:
                if kind == "out":
                    reason = self.db.execute("SELECT reason FROM sent WHERE did=? AND ref=? AND state=?", (did, key, state)).fetchone()
                    statuses.append({"ref": key, **told(state, reason and reason[0])})
                    continue
                row = json.loads(self.db.execute("SELECT row FROM incoming WHERE did=? AND id=?", (did, key)).fetchone()[0])
                row["media"] = [{"ref": f"{key}/{n}", "type": mimetypes.guess_type(urllib.parse.urlsplit(u).path)[0] or "application/octet-stream"}
                                for n, u in enumerate(row["media"])]
                messages.append(dict(row, id=key))
            return {"messages": messages, "statuses": statuses, "cursor": f"{self.epoch}-{seq}", "more": len(events) > PAGE}

    def attachment(self, did, key, n):
        with self.lock:
            found = self.db.execute("SELECT url, data, tries FROM pictures WHERE did=? AND id=? AND n=?", (did, key, n)).fetchone()
        if not found or found[1]:
            return found and found[1]
        try:
            data = self.media(found[0])
        except ProviderDown:
            with self.lock:
                self.db.execute("UPDATE pictures SET tries=tries+1, due=? WHERE did=? AND id=? AND n=?", (self.clock() + 5 * 2 ** min(found[2], 10), did, key, n))
            raise
        with self.lock:
            self.db.execute("UPDATE pictures SET data=? WHERE did=? AND id=? AND n=?", (data, did, key, n))
        return data

    def send(self, did, ref, to, text, media, retry=False):
        """Returns (http code, answer). A ref is sent at most once unless voip.ms refused it, or the person asks for another try
        (`retry`) of one that was not delivered. A repeat without `retry` is only the phone asking what became of it."""
        peer = to[1:] if len(to) == 11 and to[0] == "1" else to
        sizes = [len(base64.b64decode(m["data"], validate=True)) for m in media]
        if not re.fullmatch(r"[\w.:-]{8,80}", ref) or not re.fullmatch(r"[2-9]\d{2}[2-9]\d{6}", peer):
            return 400, {"error": "bad_request"}
        if not (text or media) or len(text) > MAX_TEXT or len(media) > MAX_MEDIA or sum(sizes) > MAX_MEDIA_BYTES or any(m["type"] not in IMAGES for m in media):
            return 422, {"error": "too_large_or_unsupported"}
        if not self.api:
            return 200, {"status": "refused", "reason": "no_login"}
        digest = hashlib.sha256(json.dumps([peer, text, media], sort_keys=True).encode()).hexdigest()
        with self.lock:
            old = self.db.execute("SELECT digest, state FROM outbox WHERE did=? AND ref=?", (did, ref)).fetchone()
            if old and old[0] != digest:
                return 409, {"error": "ref_reused"}
            if old and old[1] != "refused" and not (retry and old[1] == "undelivered"):
                if old[1] == "pending":
                    self.poll(did, force=True)
                return 200, told(*self.db.execute("SELECT state, reason FROM sent WHERE did=? AND ref=?", (did, ref)).fetchone())
            # What the phone has not read of the earlier try must not be taken for the outcome of this one.
            self.db.execute("DELETE FROM events WHERE did=? AND kind='out' AND key=?", (did, ref))
            # Nor may voip.ms' row or alert of the earlier try.
            self.db.execute("INSERT OR IGNORE INTO tries SELECT did, provider_id, ? FROM outbox WHERE did=? AND ref=? AND provider_id!=''", (self.clock(), did, ref))
            self.db.execute("INSERT OR REPLACE INTO outbox VALUES(?,?,?,?,?,?,?,'pending','')", (did, ref, digest, peer, text, len(media), self.clock()))
            files = {f"media{n + 1}": f"data:{m['type']};base64,{m['data']}" for n, m in enumerate(media)}
            try:
                answer = self.api("sendMMS", did=did, dst=peer, message=text, **files)
            except ProviderDown:
                return 200, {"status": "pending"}
            good = answer.get("status") == "success"
            reason, pid = "" if good else carrier_reason(answer.get("status")), str(answer.get("mms") or "") if good else ""
            self.db.execute("BEGIN IMMEDIATE")   # one step for an alert, which has a connection of its own
            try:
                self.state(did, ref, "accepted" if good else "refused", pid, reason)
                if pid:
                    self.settle(self.db, did, pid)
                self.db.execute("COMMIT")
            except BaseException:
                self.db.execute("ROLLBACK")
                raise
            return 200, told(*self.db.execute("SELECT state, reason FROM sent WHERE did=? AND ref=?", (did, ref)).fetchone())


class Limit:
    """Requests per minute and kind. Good requests are counted apart from bad ones, so guessing cannot lock the phone out."""

    def __init__(self, clock=time.monotonic):
        self.clock, self.lock, self.seen = clock, threading.Lock(), {}

    def ok(self, kind, who=""):
        minute = int(self.clock() // 60)
        with self.lock:
            at, count = self.seen.get((kind, who), (minute, 0))
            count = count + 1 if at == minute else 1
            self.seen[kind, who] = (minute, count)
            return count <= PER_MINUTE[kind]


def handler(relay, lines):
    limit, hooks = Limit(), {hashlib.sha256(relay.hook_secret(line["did"]).encode()).hexdigest(): line["did"] for line in lines}

    class Handler(BaseHTTPRequestHandler):
        server_version, sys_version, timeout = "relay", "", 60

        def log_message(self, *args):
            pass

        def did(self):
            token = (self.headers.get("Authorization") or "").removeprefix("Bearer ")
            seen, found = hashlib.sha256(token.encode()).hexdigest(), None
            for known, did in [(line["token_sha256"], line["did"]) for line in lines if line.get("token_sha256")] + relay.phones():
                if hmac.compare_digest(seen, known):
                    found = did
            return found

        def answer(self, code, body, kind="application/json"):
            data = body if isinstance(body, bytes) else json.dumps(body).encode()
            path = self.path.split("?")[0]   # never the path itself: the alert's path is its secret
            kind_of = next((k for k in ("/v1/messages", "/v1/media", "/v1/pair", "/v1/push", "/hook") if path.startswith(k)), "other")
            print(time.strftime("%H:%M:%SZ", time.gmtime()), self.command, kind_of, code, flush=True)
            self.send_response(code)
            for name, value in (("Content-Type", kind), ("Content-Length", str(len(data))), ("Cache-Control", "no-store")):
                self.send_header(name, value)
            self.end_headers()
            self.wfile.write(data)

        def serve(self, work):
            did = self.did()
            if not did:
                return self.refuse()
            if not limit.ok("phone", did):
                return self.answer(429, {"error": "too_many"})
            try:
                self.answer(*work(did, urllib.parse.urlsplit(self.path)))
            except ProviderDown as error:
                self.answer(502, {"error": str(error)})
            except (ValueError, KeyError, TypeError):
                self.answer(400, {"error": "bad_request"})

        def refuse(self):
            self.close_connection = True
            self.answer(401 if limit.ok("unauthorized") else 429, {"error": "unauthorized"})

        def size(self):
            length = self.headers.get("Content-Length") or "0"
            return int(length) if re.fullmatch(r"[0-9]{1,9}", length) else -1

        def pair(self):
            size = self.size()
            try:
                paired = relay.pair(json.loads(self.rfile.read(size))["code"]) if 0 < size <= 1000 else None
            except (ValueError, KeyError, TypeError, AttributeError):
                paired = None
            self.answer(200, paired) if paired else self.refuse()

        def hook(self):
            seen, did = hashlib.sha256(self.path.split("?")[0].removeprefix("/hook/").encode()).hexdigest(), None
            for known in hooks:
                if hmac.compare_digest(seen, known):
                    did = hooks[known]
            size = self.size()
            if not did:
                return self.refuse()
            if not 0 < size <= MAX_ALERT or not limit.ok("alert", did):
                self.close_connection = True
                return self.answer(413 if size > MAX_ALERT else 429, b"no", "text/plain")
            try:
                good = relay.alert(did, self.rfile.read(size))
            except (ValueError, KeyError, TypeError, AttributeError):
                good = False
            self.answer(200 if good else 400, b"ok" if good else b"no", "text/plain")

        def do_GET(self):
            def work(did, url):
                if url.path == "/v1/messages":
                    return 200, relay.messages(did, dict(urllib.parse.parse_qsl(url.query)).get("after", ""))
                wanted = re.fullmatch(r"/v1/media/(\d{1,20})/(\d)", url.path)
                data = wanted and relay.attachment(did, wanted[1], int(wanted[2]))
                return (200, data, "application/octet-stream") if data else (404, {"error": "not_found"})
            self.serve(work)

        def do_POST(self):
            if self.path.startswith("/hook/"):
                return self.hook()
            if self.path == "/v1/pair":
                return self.pair()

            def work(did, url):
                size = self.size()
                if url.path not in ("/v1/messages", "/v1/push") or not 0 < size <= MAX_BODY:
                    self.close_connection = True
                    return 413 if size > MAX_BODY else 404, {"error": "not_accepted"}
                m = json.loads(self.rfile.read(size))
                if url.path == "/v1/push":
                    return relay.push(did, m["endpoint"])
                return relay.send(did, m["ref"], m["to"], m.get("text") or "", m.get("media") or [], m.get("retry") is True)
            self.serve(work)
    return Handler


class Server(ThreadingHTTPServer):
    """At most MAX_CONNECTIONS at once; one more is closed before it gets a thread."""

    def __init__(self, *args):
        self.free = threading.BoundedSemaphore(MAX_CONNECTIONS)
        super().__init__(*args)

    def handle_error(self, request, address):
        print("connection", sys.exc_info()[0].__name__, flush=True)   # mostly a client that hung up

    def process_request(self, request, address):
        if not self.free.acquire(blocking=False):
            return self.shutdown_request(request)
        try:
            super().process_request(request, address)
        except BaseException:
            self.free.release()
            raise

    def process_request_thread(self, request, address):
        try:
            super().process_request_thread(request, address)
        finally:
            self.free.release()


def serve(config, api):
    lines = [line for line in config["lines"] if re.fullmatch(r"\d{10}", line["did"]) and re.fullmatch(r"([0-9a-f]{64})?", line.get("token_sha256", ""))]
    if not lines or len(lines) != len(config["lines"]):
        sys.exit("each line needs a 10-digit did")
    bind = config.get("bind", "127.0.0.1")
    if bind != "127.0.0.1" and not config.get("tls_cert"):
        sys.exit("refusing to listen beyond loopback without tls_cert")
    os.umask(0o077)
    relay = Relay(config["db"], api, all_texts=[line["did"] for line in lines if line.get("all_texts")])
    server = Server((bind, config.get("port", 8790)), handler(relay, lines))
    threading.Thread(target=relay.run, args=([line["did"] for line in lines],), daemon=True).start()
    if config.get("tls_cert"):
        context = ssl.create_default_context(ssl.Purpose.CLIENT_AUTH)
        context.load_cert_chain(config["tls_cert"], config["tls_key"])
        server.socket = context.wrap_socket(server.socket, server_side=True, do_handshake_on_connect=False)
    server.serve_forever()


def login(config):
    """The voip.ms login, or None for a relay that only receives."""
    if "api_password_file" not in config:
        return None
    return voipms_api(*(open(config[name]).read().strip() for name in ("api_username_file", "api_password_file")))


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    settings = json.load(open(sys.argv[1]))
    serve(settings, login(settings))
