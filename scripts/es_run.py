#!/usr/bin/env python3
"""es_run.py -- Step 0 client-side script runner (EvenSteven "script-native" lane, scripts-only P0).

`es_run.py run <file.es>`: one command, line-oriented POT script, one result file
(result.json schema evensteven.result.v1 + <40-line result.txt). Client-only tooling:
this file drives the merged #507 door THROUGH main's scripts/es-remote CLI as a
subprocess per poll (POST507-P0PACKET §3.2 Option A) -- no own envelope, crypto, frame
codec or transport re-implementation; envelope signing/nonce/skew and #760 strict JSON
stay in scripts/es-remote. Python 3 stdlib only.

SCOPE (scripts-only P0, no app change): no marker/mode claims. The door-guard word filter
below is WORD-ONLY pre-dispatch defence on use/act lines; it does NOT enforce the
HARD-STOP mode/marker rules app-side (marker arming happens outside POT dispatch:
settings toggle, es-remote pair run-as, SFS rebind) -- P0 never claims D1 enforcement.
Keys: an ENROLLED key is required. Pass --key PATH, else es-remote's own lookup
($ES_REMOTE_KEY, then ~/.config/es-remote/key.json) applies; no key is generated.

Door lines (use/act) must be real es-remote actions, e.g.
`act action.tap op=tap ref=X`; anything else is a usage error before any dispatch.

TRANSPORTS: default (no --demo-fake) probes the door through `es-remote ping/status`
exit code; unreachable -> DoorTransportStub REFUSES (exit 2, clear message naming the
door endpoint and --demo-fake, no result written); reachable -> EsRemoteCliTransport
drives scripts/es-remote seen/act/raw as subprocess per poll. FakeTransport runs ONLY
behind explicit --demo-fake (loud offline-only warning; never a door substitute).

HARD STOP (GOAL-script-native.md l.18-27) carried into the runner:
- no mode toggle verb, no secrets in scripts, no sleep verb, no shell escape;
- RESULT ARTIFACTS (result.json/result.txt) are schema-ALLOWLIST copies: only enumerated
  safe fields from door answers are copied (audit-ring fields, seen node kinds, mapped
  figures); everything not allowlisted is DROPPED, including secrets under innocent key
  names and inside key names (B-14). credentials/keys/tokens absent by construction.
- Steve ruling 2026-12-20: debug mode unredacted app-side, credentials never collected;
  artifact side keeps l.23 enforcement (allowlist) regardless of mode.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import sys
import time as _time
from typing import Any, Dict, List, Optional, Protocol, Tuple

SCHEMA = "evensteven.result.v1"
REDACTED = "[REDACTED]"
POLL_INTERVAL = 0.05  # virtual seconds between condition polls (backoff base)


class PollBackoff:
    """Poll delay schedule: base doubles up to cap (real-clock friendly).

    FakeClock.sleep() advances virtual time instantly by the delay, so tests
    stay fast while the schedule (and poll count) stays bounded; RealClock
    actually waits, and backoff keeps a long window from busy-polling.
    """

    def __init__(self, base: float = POLL_INTERVAL, cap: float = 0.5) -> None:
        self.base = float(base)
        self.cap = float(cap)
        self.delay = float(base)
        self.polls = 0

    def next(self) -> float:
        self.polls += 1
        d = self.delay
        self.delay = min(self.delay * 2.0, self.cap)
        return d

    def sleep(self, clock: Clock, remaining: float) -> None:
        delay = min(self.next(), max(remaining, 0.0))
        if delay > 0:
            clock.sleep(delay)


# --------------------------------------------------------------------------
# scrubbing (field-wise, at the source)
# --------------------------------------------------------------------------

_TRANSLIT = {
    "æ": "a", "œ": "o", "ß": "ss", "ø": "o", "đ": "d", "ł": "l",
    "þ": "p", "ð": "d", "ı": "i",
}


def _translit(s: str) -> str:
    """Transliterate latin diacritics to ascii (defence in depth: key folding).

    NFKC does not fold ä->a; a secret under a pässword-style key must still be
    caught by secret-key detection. Full-width/ZWSP are already folded by NFKC.
    """
    import unicodedata
    out = []
    for ch in s:
        if ch in _TRANSLIT:
            out.append(_TRANSLIT[ch])
            continue
        d = unicodedata.normalize("NFKD", ch)
        d = "".join(c for c in d if not unicodedata.combining(c))
        out.append(d)
    folded = "".join(out)
    folded = unicodedata.normalize("NFKC", folded)
    return folded


def _norm(s: str) -> str:
    s = _translit(str(s)).casefold()
    s = "".join(ch for ch in s if ch not in "\u200b\u200c\u200d\ufeff")
    return re.sub(r"[^a-z0-9]", "", s)


_SECRET_PATTERNS = [
    "password", "passwd", "pwd", "secret", "token", "privatekey", "apikey",
    "credential", "messagetext", "message", "msg", "body", "text", "textcontent",
    "sms", "auth", "authheader", "authorization", "authorizationheader",
    "cookie", "setcookie", "bearer", "basic", "digest", "passphrase", "pin",
    "pem", "pkcs8", "signingkey", "sipuser", "authuser", "realm", "snippet",
    "preview", "lastmessage", "payload",
]
_CONTACT_PATTERNS = [
    "peerlabel", "peername", "contact", "displayname", "username", "caller",
    "callee", "label", "name", "fullname", "nickname", "fullnumber",
    "phonenumber", "from", "remoteidentity", "tailnet", "identity",
]


def _pat_match(patterns: List[str], key: str) -> bool:
    k = _norm(key)
    for p in patterns:
        if p == k:
            return True
        if p in k:
            if len(p) <= 4:
                if k.startswith(p) or k.endswith(p):
                    return True
            else:
                return True
    return False


def _secret_key(key: str) -> bool:
    return _pat_match(_SECRET_PATTERNS, key)


def _contact_key(key: str) -> bool:
    return _pat_match(_CONTACT_PATTERNS, key)


def _id_key(key: str) -> bool:
    k = _norm(key)
    if k.endswith("id") or k == "id" or "keyid" in k:
        return True
    if k in ("action", "verb", "kind", "type", "seq", "ts", "schema", "verdict"):
        return True
    return False


def mask_digits(text: str) -> str:
    """Mask digit runs >=7 digits (phone-number-like / long-digit strings).

    Keeps the last 4 digits of each masked span; separators/plus/letters stay.
    """
    out = []
    i = 0
    n = len(text)
    while i < n:
        c = text[i]
        if c.isdigit():
            j = i
            digits = 0
            while j < n:
                ch = text[j]
                if ch.isdigit():
                    digits += 1
                    j += 1
                elif ch in "().+-" or ch.isspace():
                    j += 1
                else:
                    break
            e = j
            while e > i and not text[e - 1].isdigit():
                e -= 1
            span = text[i:e]
            if digits >= 7:
                dpos = [q for q, cc in enumerate(span) if cc.isdigit()]
                keep = set(dpos[-4:]) if len(dpos) >= 4 else set(dpos)
                masked = "".join(
                    cc if (not cc.isdigit() or q in keep) else "*"
                    for q, cc in enumerate(span)
                )
                out.append(masked)
            else:
                out.append(span)
            i = e
        else:
            out.append(c)
            i += 1
    return "".join(out)


def scrub_value(value: Any, key: Optional[str] = None) -> Any:
    if key is not None and (_secret_key(key) or _contact_key(key)):
        return REDACTED
    if isinstance(value, dict):
        return scrub_dict(value)
    if isinstance(value, list):
        return [scrub_value(v) for v in value]
    if isinstance(value, str):
        if key is not None and _id_key(key):
            if "keyid" in _norm(key):
                if any(sub in _fold(value) for sub in _STRONG_SUBSTR):
                    return REDACTED
                return value
            t = _fold(value)
            if (_PEM_RE.search(value) or _BEARER_RE.match(t)
                    or _BASE64_LONG_RE.search(t) or _HEX_LONG_RE.search(t)):
                return REDACTED
            if any(sub in t for sub in _STRONG_SUBSTR):
                return REDACTED
            return value
        return scrub_text(value)
    if isinstance(value, bool) or value is None:
        return value
    if isinstance(value, int):
        if abs(value) >= 10 ** 15:
            return REDACTED
        return value
    if isinstance(value, float):
        return value
    return value


def scrub_dict(d: Dict[str, Any]) -> Dict[str, Any]:
    out = {}
    for k, v in d.items():
        if _secret_key(k) or _contact_key(k):
            out[k] = REDACTED
        else:
            out[k] = scrub_value(v, k)
    return out


def scrub(obj: Any) -> Any:
    if isinstance(obj, dict):
        return scrub_dict(obj)
    if isinstance(obj, list):
        return [scrub(x) for x in obj]
    return scrub_value(obj)


# --------------------------------------------------------------------------
# schema-ALLOWLIST result copying (artifact side, HARD STOP l.23 enforcement)
# --------------------------------------------------------------------------
# Only enumerated safe fields from door answers are copied into result.json/txt.
# Anything not allowlisted is DROPPED -- secrets under innocent key names and
# inside key names (B-14) cannot survive because non-allowlisted keys never
# reach the artifact. Allowlisted values still pass through scrub() defence
# in depth. Refreshed to the merged-main door wire fields (POST507-P0PACKET
# §1.1 seenWireJson): nodes/call/accounts/session safe leaves only; unsafe
# leaves (text/value/contentDescription/stateDescription/remoteNumber/
# remoteName/peerLabel/controllerLabel/lineLabel...) never copied.

ALLOW_EVENT_FIELDS = frozenset((
    "sequenceId", "timestampMs", "requestId", "keyId", "transport",
    "action", "outcome", "durationMs",
))

# fail-closed value checks: a value that is not schema-shaped is DROPPED, so a
# hostile door answer cannot smuggle a credential under an allowlisted field name.
TRANSPORT_ENUM = frozenset(("ADB_LOOPBACK", "TSNET"))
OUTCOME_ENUM = frozenset(("ACCEPTED", "DUPLICATE_IDEMPOTENT", "REJECTED_DISABLED",
                          "REJECTED_SIGNATURE", "REJECTED_SKEW", "REJECTED_REPLAY",
                          "REJECTED_CONFLICT", "REJECTED_EMERGENCY", "REJECTED_MALFORMED"))
CALL_STATE_ENUM = frozenset(("idle", "incoming", "outgoing", "ringing", "active",
                             "held", "ended", "error"))
CALL_DIRECTION_ENUM = frozenset(("incoming", "outgoing"))
ACCOUNT_REG_ENUM = frozenset(("registered", "registering", "unregistered",
                              "failed", "disabled"))
SESSION_TRANSPORT_ENUM = frozenset(("loopback", "tsnet"))
NOTIF_KIND_ENUM = frozenset(("incoming_call", "ongoing_call", "missed_call", "sms",
                             "foreground_service", "push", "other"))
FREE_CHARSET = re.compile(r"^[A-Za-z0-9._:@/\- ]{1,128}$")
_SECRET_WORD_BOUNDARY = re.compile(
    r"(?i)\b(password|passwd|secret|token|privatekey|apikey|credential|passphrase|"
    r"pem|bearer|basic|digest|cookie|authorization|messagetext|message|msg|body|sms|"
    r"snippet|preview|lastmessage|payload|pin|realm|sipuser|authuser)\b")

# concatenated/one-token secrets under innocent keys (seat C BLOCKER #2):
# word-boundary misses supersecretpassword/password123/authtoken123; substring
# match fail-closed REDACTs them (over-redaction acceptable, never a leak).
# "token" itself stays word-boundary-only so legit action names like
# token-refresh survive; auth*/secret* concatenations still caught.
_STRONG_SUBSTR = ("password", "passwd", "secret", "privatekey", "apikey",
                  "credential", "passphrase", "bearer", "authorization", "cookie",
                  "authuser", "sipuser", "realm", "auth")


def _enum_ok(value: Any, allowed: frozenset) -> bool:
    return isinstance(value, str) and value in allowed


def _free_str_ok(value: Any) -> bool:
    if not isinstance(value, str) or not FREE_CHARSET.match(value):
        return False
    if _SECRET_WORD_BOUNDARY.search(value):
        return False
    folded = value.casefold()
    if any(s in folded for s in _STRONG_SUBSTR):
        return False
    return True


def _bool_ok(value: Any) -> bool:
    return isinstance(value, bool)


def _num_ok(value: Any) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool)

ALLOW_NODE_FIELDS = frozenset((
    "ref", "testTag", "nodeId", "kind", "role", "enabled", "checked", "selected",
    "focused", "clickable", "editable", "bounds", "availableActions", "children",
))

ALLOW_CALL_FIELDS = frozenset(("state", "direction", "isVideo", "muted",
                               "speaker", "held", "durationSec", "activeCallCount"))
ALLOW_ACCOUNT_FIELDS = frozenset(("id", "registration", "enabled", "useEmbeddedTailscale"))
ALLOW_SESSION_FIELDS = frozenset(("active", "transport", "idleTimeoutSec"))
ALLOW_NOTIFICATION_FIELDS = frozenset(("id", "kind"))

# figures mappings: result figures <- door telemetry paths (refresh from seat B Q7)
FIGURE_MAP = {
    "sipFigures": {
        "bytesSent": ("telemetry", "media", "rtp", "bytesSent"),
        "bytesRecv": ("telemetry", "media", "rtp", "bytesReceived"),
        "packetsLost": ("telemetry", "media", "rtp", "packetsLost"),
    },
    "mediaFigures": {
        "jitterMs": ("telemetry", "media", "rtp", "jitterMs"),
        "rttMs": ("telemetry", "media", "rtp", "rttMs"),
    },
}


def _dict_filter(obj: Dict[str, Any], allowed: frozenset) -> Dict[str, Any]:
    return {k: v for k, v in obj.items() if k in allowed}


def _keep_bool(v: Any) -> bool:
    return isinstance(v, bool)


def _keep_num(v: Any) -> bool:
    return isinstance(v, (int, float)) and not isinstance(v, bool)


def _keep_free(v: Any) -> bool:
    return _free_str_ok(v)


def allowlist_node(node: Any) -> Any:
    if not isinstance(node, dict):
        return node if _keep_free(node) or _keep_num(node) else None
    out: Dict[str, Any] = {}
    for k, v in node.items():
        if k not in ALLOW_NODE_FIELDS:
            continue
        if k in ("enabled", "checked", "selected", "focused", "clickable", "editable"):
            if _keep_bool(v):
                out[k] = v
        elif k in ("ref", "testTag", "nodeId", "kind", "role"):
            if _keep_free(v):
                out[k] = v
        elif k == "availableActions" and isinstance(v, list):
            out[k] = [a for a in v if isinstance(a, str) and a in
                      frozenset(("tap", "long_press", "swipe", "text_input", "dtmf", "key"))]
        elif k == "bounds" and isinstance(v, dict):
            b = {kk: vv for kk, vv in v.items()
                 if kk in ("left", "top", "right", "bottom") and _keep_num(vv)}
            if b:
                out[k] = b
        elif k == "children" and isinstance(v, list):
            kids = [allowlist_node(c) for c in v]
            kids = [c for c in kids if c is not None]
            if kids:
                out[k] = kids
    return out


def allowlist_state(answer: Any) -> Any:
    """Copy only allowlisted safe fields out of a door seenTree-shaped answer."""
    if isinstance(answer, list):
        return [allowlist_state(x) for x in answer]
    if not isinstance(answer, dict):
        return answer
    out: Dict[str, Any] = {}
    for k, v in answer.items():
        if k == "nodes" and isinstance(v, list):
            out[k] = [allowlist_node(n) for n in v]
        elif k == "call" and isinstance(v, dict):
            c: Dict[str, Any] = {}
            for fk, fv in v.items():
                if fk == "state" and _enum_ok(fv, CALL_STATE_ENUM):
                    c[fk] = fv
                elif fk == "direction" and (fv is None or _enum_ok(fv, CALL_DIRECTION_ENUM)):
                    c[fk] = fv
                elif fk in ("isVideo", "muted", "speaker", "held") and _keep_bool(fv):
                    c[fk] = fv
                elif fk == "durationSec" and _keep_num(fv):
                    c[fk] = fv
                elif fk == "activeCallCount" and _keep_num(fv):
                    c[fk] = fv
            if c:
                out[k] = c
        elif k == "accounts" and isinstance(v, list):
            accs = []
            for a in v:
                if not isinstance(a, dict):
                    continue
                ac: Dict[str, Any] = {}
                for fk, fv in a.items():
                    if fk == "registration" and _enum_ok(fv, ACCOUNT_REG_ENUM):
                        ac[fk] = fv
                    elif fk == "id" and _keep_free(fv):
                        ac[fk] = fv
                    elif fk in ("enabled", "useEmbeddedTailscale") and _keep_bool(fv):
                        ac[fk] = fv
                if ac:
                    accs.append(ac)
            if accs:
                out[k] = accs
        elif k == "session" and isinstance(v, dict):
            s: Dict[str, Any] = {}
            for fk, fv in v.items():
                if fk == "active" and _keep_bool(fv):
                    s[fk] = fv
                elif fk == "transport" and (fv is None or _enum_ok(fv, SESSION_TRANSPORT_ENUM)):
                    s[fk] = fv
                elif fk == "idleTimeoutSec" and (fv is None or _keep_num(fv)):
                    s[fk] = fv
            if s:
                out[k] = s
        elif k == "notifications" and isinstance(v, list):
            notifs = []
            for n in v:
                if not isinstance(n, dict):
                    continue
                nt: Dict[str, Any] = {}
                for fk, fv in n.items():
                    if fk == "kind" and _enum_ok(fv, NOTIF_KIND_ENUM):
                        nt[fk] = fv
                    elif fk == "id" and _keep_free(fv):
                        nt[fk] = fv
                if nt:
                    notifs.append(nt)
            if notifs:
                out[k] = notifs
        elif k == "v" and isinstance(v, int) and not isinstance(v, bool) and v == 1:
            out[k] = v  # wire v=1 both ways (POST507 §1.1): any other version dropped
        elif k in ("screen", "tab", "revision") and (
                _keep_free(v) or _keep_num(v) or v is None):
            out[k] = v
        elif k == "dialogStack" and isinstance(v, list):
            out[k] = [d for d in v if _keep_free(d)]
        # telemetry and everything else dropped wholesale
    return out


def allowlist_events(events: Any) -> List[Any]:
    """Audit-ring-shaped events: keep allowlisted entry fields only, fail-closed."""
    if events is None:
        return []
    if isinstance(events, dict) and isinstance(events.get("entries"), list):
        events = events["entries"]
    if not isinstance(events, list):
        return []
    out = []
    for e in events:
        if not isinstance(e, dict):
            continue
        ev: Dict[str, Any] = {}
        for k, v in e.items():
            if k in ("sequenceId", "timestampMs", "durationMs") and _keep_num(v):
                ev[k] = v
            elif k == "requestId" and _keep_free(v):
                ev[k] = v
            elif k == "keyId" and _keep_free(v):
                ev[k] = v
            elif k == "transport" and _enum_ok(v, TRANSPORT_ENUM):
                ev[k] = v
            elif k == "action" and _keep_free(v):
                ev[k] = v
            elif k == "outcome" and _enum_ok(v, OUTCOME_ENUM):
                ev[k] = v
        if ev:
            out.append(ev)
    return out


def _path_get(obj: Any, path: tuple) -> Any:
    cur = obj
    for seg in path:
        if isinstance(cur, dict):
            cur = cur.get(seg)
        elif isinstance(cur, list):
            try:
                cur = cur[int(seg)]
            except (ValueError, IndexError):
                return None
        else:
            return None
    return cur


def figure_map(answer: Any) -> Dict[str, Dict[str, Any]]:
    figs: Dict[str, Dict[str, Any]] = {}
    for fig, mapping in FIGURE_MAP.items():
        entry: Dict[str, Any] = {}
        for out_name, path in mapping.items():
            val = _path_get(answer, path)
            if val is not None and isinstance(val, (int, float)) and not isinstance(val, bool):
                entry[out_name] = val
        if entry:
            figs[fig] = entry
    return figs


# --------------------------------------------------------------------------
# clock (injectable monotonic; virtual by default, real only when injected)
# --------------------------------------------------------------------------

class Clock(Protocol):
    def now(self) -> float: ...
    def sleep(self, seconds: float) -> None: ...


class FakeClock:
    """Virtual monotonic clock; sleep() advances instantly (no real waiting)."""

    def __init__(self, start: float = 0.0) -> None:
        self._now = float(start)

    def now(self) -> float:
        return self._now

    def sleep(self, seconds: float) -> None:
        if seconds > 0:
            self._now += float(seconds)


class RealClock:
    """Real monotonic clock; injected explicitly when real time is wanted."""

    def now(self) -> float:
        return _time.monotonic()

    def sleep(self, seconds: float) -> None:
        if seconds > 0:
            _time.sleep(seconds)


# --------------------------------------------------------------------------
# transport
# --------------------------------------------------------------------------

class Transport(Protocol):
    """Door transport protocol: snapshot()/events()/dispatch(line)."""

    def snapshot(self) -> Dict[str, Any]: ...

    def events(self) -> List[Dict[str, Any]]: ...

    def dispatch(self, line: str) -> None: ...


class TransportBase:
    """Concrete base: every method raises, so a partial transport never silently drops."""

    def snapshot(self) -> Dict[str, Any]:
        raise NotImplementedError("transport cannot snapshot")

    def events(self) -> List[Dict[str, Any]]:
        raise NotImplementedError("transport cannot events")

    def dispatch(self, line: str) -> None:
        raise NotImplementedError("transport cannot dispatch door commands")


DOOR_HOST = os.environ.get("ES_DOOR_HOST", "127.0.0.1")
DOOR_PORT = int(os.environ.get("ES_DOOR_PORT", "8477"))
ES_REMOTE_CLI = os.environ.get(
    "ES_RUN_REMOTE_CLI") or os.path.join(os.path.dirname(os.path.abspath(__file__)), "es-remote")
PROBE_TIMEOUT = float(os.environ.get("ES_RUN_PROBE_TIMEOUT", "3.0"))
CLI_TIMEOUT = float(os.environ.get("ES_RUN_CLI_TIMEOUT", "20.0"))

# es-remote transport-failure stderr shapes (exit 1) vs door-answered errorBody JSON.
_TRANSPORT_FAIL_RE = re.compile(
    r"connection refused|timeout after|transport error|unexpected transport failure|"
    r"malformed response|key file not found|run 'keygen' first|no device|adb ")


class DoorNotReachable(Exception):
    """The default transport refuses to run: no EvenSteven door is reachable."""


class DoorRefused(Exception):
    """The door refused a dispatched door command (fail-closed, never silent)."""


def _scrubbed(text: str) -> str:
    return scrub_text(text or "")


def _run_cli(argv: List[str], timeout: float) -> Tuple[int, str, str]:
    """Run scripts/es-remote as subprocess; return (exit, stdout, stderr)."""
    import subprocess
    try:
        proc = subprocess.run(argv, capture_output=True, text=True, timeout=timeout)
    except FileNotFoundError as exc:
        raise DoorNotReachable("es-remote CLI not found: %s" % _scrubbed(str(exc)))
    except subprocess.TimeoutExpired:
        raise DoorNotReachable("es-remote CLI timed out")
    except OSError as exc:
        raise DoorNotReachable("es-remote CLI could not run: %s" % _scrubbed(str(exc)))
    return proc.returncode, proc.stdout or "", proc.stderr or ""


def es_remote_probe(host: str = DOOR_HOST, port: int = DOOR_PORT,
                    timeout: float = PROBE_TIMEOUT, key: Optional[str] = None) -> bool:
    """Reachability probe through scripts/es-remote ping/status exit code.

    POST507-P0PACKET §3.2 Option A: the probe inherits the CLI's own envelope/key
    handling instead of a raw TCP connect. exit 0 = door answered sessionStatus;
    exit 1 with a JSON errorBody on stderr = door answered fail-closed (reachable);
    exit 1/2 transport-failure or CLI-unusable stderr = unreachable. No raw TCP.
    """
    argv = [sys.executable, ES_REMOTE_CLI, "ping", "--device", "%s:%d" % (host, port),
            "--timeout", str(timeout)]
    if key:
        argv += ["--key", key]
    try:
        code, out, err = _run_cli(argv, timeout=timeout + 5.0)
    except DoorNotReachable:
        return False
    if code == 0:
        return True
    if code == 1:
        err_s = err or ""
        stripped = err_s.strip()
        if stripped.startswith("{"):
            try:
                json.loads(stripped)
                return True  # door answered an errorBody (fail-closed auth): door up
            except ValueError:
                return False
        if _TRANSPORT_FAIL_RE.search(err_s):
            return False
        return False
    return False


# injectable probe seam for hermetic unit tests (no real CLI/port in tests)
_default_probe = es_remote_probe


def set_probe(fn) -> None:
    global _default_probe
    _default_probe = fn


def door_reachable(timeout: float = PROBE_TIMEOUT, key: Optional[str] = None) -> bool:
    extra = {"key": key} if key else {}
    return bool(_default_probe(DOOR_HOST, DOOR_PORT, timeout, **extra))


class DoorTransportStub(TransportBase):
    """REFUSING fallback transport object: nothing ever silently demo-fakes a door.

    Client-only Step 0: the door itself is NOT re-implemented here -- the runner
    drives main's scripts/es-remote CLI (merged #507 door). main() refuses with
    exit 2 directly when the probe says unreachable (this object is then never
    constructed in the default path); the stub remains the explicit refusal
    marker for tests and injected transports.
    FakeTransport runs only behind the explicit --demo-fake flag.
    """

    def snapshot(self) -> Dict[str, Any]:
        raise NotImplementedError(
            "no door reachable: the #507 door is driven by scripts/es-remote; "
            "Step 0 is client-only (pass --demo-fake only for the offline demo)"
        )

    def events(self) -> List[Dict[str, Any]]:
        raise NotImplementedError(
            "no door reachable: the #507 door is driven by scripts/es-remote; "
            "Step 0 is client-only (pass --demo-fake only for the offline demo)"
        )

    def dispatch(self, line: str) -> None:
        raise NotImplementedError(
            "no door reachable: the #507 door is driven by scripts/es-remote; "
            "Step 0 is client-only (pass --demo-fake only for the offline demo)"
        )


class FakeTransport(TransportBase):
    """Scripted door for tests/examples: timeline of (at, snapshot, events).

    snapshot()/events() answer at the current virtual time (latest entry with
    at <= now; ties -> later entry). dispatch(line) logs the door command and
    advances the scripted door response instantly (clock jumps to next entry).
    """

    def __init__(self, timeline: List[Dict[str, Any]], clock: Clock) -> None:
        self.timeline = sorted(timeline, key=lambda e: float(e.get("at", 0.0)))
        self.clock = clock
        self.door_log: List[str] = []

    def _at_now(self) -> List[Dict[str, Any]]:
        now = self.clock.now()
        return [e for e in self.timeline if float(e.get("at", 0.0)) <= now + 1e-9]

    def snapshot(self) -> Dict[str, Any]:
        past = self._at_now()
        if not past:
            return dict(self.timeline[0].get("snapshot", {})) if self.timeline else {}
        return dict(past[-1].get("snapshot", {}))

    def events(self) -> List[Dict[str, Any]]:
        evs: List[Dict[str, Any]] = []
        for e in self._at_now():
            evs.extend(e.get("events", []))
        return evs

    def dispatch(self, line: str) -> None:
        self.door_log.append(line)
        nxt = None
        now = self.clock.now()
        for e in self.timeline:
            at = float(e.get("at", 0.0))
            if at > now + 1e-9:
                nxt = at
                break
        if nxt is not None:
            self.clock.sleep(nxt - now)


class EsRemoteCliTransport(TransportBase):
    """Option-A transport: drives main's scripts/es-remote CLI as subprocess per poll.

    POST507-P0PACKET §3.2: thin client over the merged #507 door CLI -- no own
    envelope/crypto/frame-codec re-implementation; signing/nonce/skew and #760
    strict JSON stay in scripts/es-remote. snapshot() = `es-remote seen` stdout;
    dispatch(line) maps POT door commands onto `es-remote raw/act`; events() is
    empty at main (the audit export is app-side RemoteControlAuditRingBuffer JSON
    with no CLI subcommand) so eventsBefore stays [] honestly until uiapi lands
    door events. --key is passed only when the caller gave one (es-remote's own
    $ES_REMOTE_KEY/default lookup otherwise); unenrolled keys fail closed: the
    door refuses every action and dispatch raises DoorRefused (script fails exit 1) --
    P0 never false-passes a refused action.
    """

    def __init__(self, es_remote: Optional[str] = None, host: str = DOOR_HOST,
                 port: int = DOOR_PORT, key_path: Optional[str] = None,
                 timeout: float = CLI_TIMEOUT,
                 run=None) -> None:
        self.es_remote = es_remote or ES_REMOTE_CLI
        self.host = host
        self.port = port
        self._key = key_path
        self.timeout = timeout
        self.run = run or _run_cli
        self.door_log: List[str] = []

    def _argv(self, subcommand: str, extra: List[str]) -> List[str]:
        key = ["--key", self._key] if self._key else []
        return [sys.executable, self.es_remote, subcommand, "--device",
                "%s:%d" % (self.host, self.port), "--timeout",
                str(self.timeout)] + key + list(extra)

    def _call(self, subcommand: str, extra: List[str]) -> Tuple[int, str, str]:
        argv = self._argv(subcommand, extra)
        return self.run(argv, self.timeout + 5.0)

    def snapshot(self) -> Dict[str, Any]:
        code, out, err = self._call("seen", [])
        if code == 0:
            try:
                data = json.loads(out)
            except ValueError:
                raise DoorNotReachable("es-remote seen printed non-JSON stdout")
            if not isinstance(data, dict):
                raise DoorNotReachable("es-remote seen answer is not an object")
            if "v" in data and not (isinstance(data["v"], int)
                                    and not isinstance(data["v"], bool) and data["v"] == 1):
                raise DoorNotReachable("door seen answer version is not v=1; refusing fail-closed")
            return data
        raise DoorNotReachable("door unreachable via es-remote seen: %s"
                               % _scrubbed((err or out)[:200]))

    def events(self) -> List[Dict[str, Any]]:
        # Audit ring export is app-side at main (RemoteControlAuditRingBuffer JSON,
        # no es-remote subcommand): nothing to poll yet; never invent events.
        return []

    def dispatch(self, line: str) -> None:
        self.door_log.append(line)
        action, payload = door_request(line)
        extra = [action, "--payload", json.dumps(payload)]
        code, out, err = self._call("raw", extra)
        if code != 0:
            raise DoorRefused("door refused %s (exit %d): %s"
                              % (action, code, _scrubbed((err or out)[:160])))


# real-door actions -> payload "op" (RemoteControlIntegration.parseSchemaPayload)
DOOR_ACTIONS = {
    "action.tap": ("tap",),
    "action.text": ("text_input", "text"),
    "action.key": ("key",),
    "action.swipe": ("swipe",),
}


def door_request(line: str) -> Tuple[str, Dict[str, str]]:
    """Map `act <action> k=v...` to (action, payload); fail loudly otherwise."""
    tokens = line.split()
    if len(tokens) < 2 or tokens[0] != "act" or tokens[1] not in DOOR_ACTIONS:
        raise EsUsageError("door command %r has no es-remote mapping (use: act %s op=... ref=...)"
                           % (line[:80], "|".join(DOOR_ACTIONS)))
    action = tokens[1]
    payload: Dict[str, str] = {}
    for kv in tokens[2:]:
        k, sep, v = kv.partition("=")
        if not sep or not k or k in payload:
            # never drop or overwrite a token silently
            raise EsUsageError("door command token %r has no es-remote mapping" % kv[:40])
        payload[k] = v
    if payload.get("op") not in DOOR_ACTIONS[action]:
        raise EsUsageError("%s needs op=%s" % (action, "|".join(DOOR_ACTIONS[action])))
    return action, payload


# --------------------------------------------------------------------------
# emergency guard (client pre-dispatch; the app-side guard stays authoritative)
# --------------------------------------------------------------------------

_GUARD = None


def _guard():
    """The repo's Python mirror of the Kotlin emergency guard (conformance)."""
    global _GUARD
    if _GUARD is None:
        import importlib.util
        path = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                            "es-remote-conformance.py")
        spec = importlib.util.spec_from_file_location("es_remote_conformance", path)
        mod = importlib.util.module_from_spec(spec)
        sys.modules[spec.name] = mod
        spec.loader.exec_module(mod)
        _GUARD = mod
    return _GUARD


def is_emergency(value: str) -> bool:
    import unicodedata
    from urllib.parse import unquote
    s = unicodedata.normalize("NFKC", unquote(value))
    s = "".join(str(unicodedata.digit(c)) if c.isdigit() else c for c in s)
    s = "".join(c for c in s if unicodedata.category(c) not in ("Cf", "Pd"))
    guard = _guard()
    return any(guard.is_emergency_target(c)
               for c in (s, s.lstrip("#*"), s.lstrip("#*").split("#")[0]))


def check_door_lines(steps: List[Dict[str, Any]]) -> None:
    """Validate every use/act line before the first dispatch (mapping + emergency)."""
    dialed = ""  # digits this script has put on the dialpad
    for step in steps:
        if step["kind"] not in ("use", "act"):
            continue
        no, raw = step["no"], step["raw"]
        blocked = "line %d: emergency number blocked" % no
        # whole line too, so spaced forms ("9 1 1") are named as emergency
        for part in [raw.partition("value=")[2]] + raw.split():
            if part and is_emergency(part.rpartition("value=")[2]):
                raise EsUsageError(blocked)
        if not door_command_allowed(raw):
            raise EsUsageError("line %d: door command not allowed (mode/pair/telemetry/dial forbidden)" % no)
        try:
            action, payload = door_request(raw)
        except EsUsageError as exc:
            raise EsUsageError("line %d: %s" % (no, exc))
        ref = payload.get("ref", "")
        key = re.match(r"^dialpad_key_(\d|star|pound)$", ref)
        call_button = ref.startswith("dialpad_") and ref.endswith("call_button") or ref in (
            "dialpad_sip_audio_button", "dialpad_sip_video_button",
            "dialpad_dual_sip_audio_button", "dialpad_dual_sip_video_button")
        if action == "action.text":
            if ref.startswith("dialpad_number"):
                dialed = payload.get("value", "")
        elif key:
            dialed += {"star": "*", "pound": "#"}.get(key.group(1), key.group(1))
            # >=3: two-digit "08" only counts once a call is attempted (0800...)
            if len(dialed) >= 3 and is_emergency(dialed):
                raise EsUsageError(blocked)
        elif ref == "dialpad_backspace":
            dialed = dialed[:-1]
        elif call_button or payload.get("keyCode") == "enter":
            if dialed and is_emergency(dialed):
                raise EsUsageError(blocked)
            dialed = ""


# --------------------------------------------------------------------------
# conditions
# --------------------------------------------------------------------------

class EsUsageError(Exception):
    pass


def parse_condition(text: str) -> Tuple[str, str, str]:
    s = text.strip()
    eq = s.find("==")
    ne = s.find("!=")
    if eq == -1 and ne == -1:
        raise EsUsageError("condition must be key==value or key!=value: %r" % text)
    if ne != -1 and (eq == -1 or ne < eq):
        op_at, op = ne, "!="
    else:
        op_at, op = eq, "=="
    key = s[:op_at].strip()
    val = s[op_at + len(op):].strip()
    if not key:
        raise EsUsageError("condition key empty: %r" % text)
    quoted = False
    if val.startswith('"') and val.endswith('"') and len(val) >= 2:
        val = val[1:-1]
        quoted = True
    elif val.startswith("'") and val.endswith("'") and len(val) >= 2:
        val = val[1:-1]
        quoted = True
    if not quoted and not val:
        raise EsUsageError("condition value empty: %r" % text)
    return key, op, val


def _as_num(v: Any) -> Optional[float]:
    try:
        if isinstance(v, bool):
            return None
        return float(v)
    except (TypeError, ValueError):
        return None


def _lookup(snapshot: Any, key: str) -> Any:
    """Flat key first (documented literal flat keys), then nested seenTree paths.

    Nested navigation: dict keys; list integer index; list element ref-match
    (nodes.main_status -> node with ref == 'main_status'). Returns (found, value).
    """
    if isinstance(snapshot, dict) and key in snapshot:
        return True, snapshot[key]
    cur: Any = snapshot
    for seg in key.split("."):
        if isinstance(cur, dict):
            if seg in cur:
                cur = cur[seg]
            else:
                return False, None
        elif isinstance(cur, list):
            if seg.isdigit():
                try:
                    cur = cur[int(seg)]
                except IndexError:
                    return False, None
            else:
                hit = None
                for el in cur:
                    if isinstance(el, dict) and seg in (el.get("ref"), el.get("testTag"),
                                                        el.get("nodeId")):
                        hit = el
                        break
                if hit is None:
                    return False, None
                cur = hit
        else:
            return False, None
    return True, cur


def condition_holds(snapshot: Dict[str, Any], key: str, op: str, expected: str) -> Tuple[bool, Any]:
    found, actual = _lookup(snapshot, key)
    if not found:
        return False, None  # fail closed: a missing key satisfies neither == nor !=
    a_num = _as_num(actual)
    e_num = _as_num(expected)
    if a_num is not None and e_num is not None:
        holds = (a_num == e_num) if op == "==" else (a_num != e_num)
        return holds, actual
    if isinstance(actual, bool):
        a_str = "true" if actual else "false"
        holds = (a_str == expected.strip().lower()) if op == "==" else (
            a_str != expected.strip().lower())
        return holds, actual
    a_str = "" if actual is None else str(actual)
    if op == "==":
        holds = (a_str == expected)
    else:
        holds = (a_str != expected)
    return holds, actual


# --------------------------------------------------------------------------
# script parsing
# --------------------------------------------------------------------------

VERBS = ("use", "act", "expect", "assert", "note")

_SECRET_WORDS = frozenset((
    "password", "passwd", "secret", "token", "privatekey", "apikey",
    "credential", "authorization", "cookie", "bearer", "basic", "digest",
    "passphrase", "pin", "pem", "realm", "sipuser", "authuser", "messagetext",
    "message", "msg", "body", "text", "sms", "snippet", "preview", "lastmessage",
    "payload",
))

_PEM_RE = re.compile(r"-----BEGIN [A-Za-z ]+-----", re.IGNORECASE)
_BASE64_LONG_RE = re.compile(r"[A-Za-z0-9+/]{40,}={0,2}")
_HEX_LONG_RE = re.compile(r"\b[0-9a-fA-F]{32,}\b")
_BEARER_RE = re.compile(r"^\s*(bearer|basic|digest)\s+", re.IGNORECASE)


def _fold(s: str) -> str:
    s = _translit(s)
    s = "".join(ch for ch in s if ch not in "\u200b\u200c\u200d\ufeff")
    return s.casefold()


def secret_shaped(s: str) -> bool:
    t = _fold(s)
    if _PEM_RE.search(t):
        return True
    if _BEARER_RE.match(t):
        return True
    if _BASE64_LONG_RE.search(t):
        return True
    if _HEX_LONG_RE.search(t):
        return True
    words = re.findall(r"[a-z0-9]+", t)
    if any(w in _SECRET_WORDS for w in words):
        return True
    if any(sub in t for sub in _STRONG_SUBSTR):
        return True
    return False


def scrub_text(s: str) -> str:
    if secret_shaped(s):
        return REDACTED
    return mask_digits(s)


def parse_script(text: str) -> List[Dict[str, Any]]:
    steps: List[Dict[str, Any]] = []
    for lineno, raw in enumerate(text.splitlines(), start=1):
        stripped = raw.strip()
        if not stripped or stripped.startswith("#"):
            continue
        parts = stripped.split(None, 1)
        verb = parts[0]
        rest = parts[1].strip() if len(parts) > 1 else ""
        if verb not in VERBS:
            raise EsUsageError("line %d: unknown verb %r" % (lineno, verb))
        step: Dict[str, Any] = {"no": lineno, "kind": verb,
                                "text": scrub_text(raw.strip()), "raw": raw.strip()}
        if step["text"] == REDACTED and raw.strip() != REDACTED:
            print("es_run: warning line %d: secret-looking content scrubbed" % lineno,
                  file=sys.stderr)
        if verb == "expect":
            if " within " not in rest:
                raise EsUsageError("line %d: expect needs ' within <seconds>'" % lineno)
            cond_s, secs_s = rest.split(" within ", 1)
            try:
                secs = float(secs_s.strip())
            except ValueError:
                raise EsUsageError("line %d: within needs seconds, got %r" % (lineno, secs_s))
            import math as _math
            if not _math.isfinite(secs) or secs < 0 or secs > 86400:
                raise EsUsageError("line %d: within seconds out of range" % lineno)
            key, op, val = parse_condition(cond_s)
            step.update({"condition": cond_s.strip(), "key": key, "op": op,
                         "expected": val, "seconds": secs})
        elif verb == "assert":
            if " for " not in rest:
                raise EsUsageError("line %d: assert needs ' for <seconds>'" % lineno)
            cond_s, secs_s = rest.split(" for ", 1)
            try:
                secs = float(secs_s.strip())
            except ValueError:
                raise EsUsageError("line %d: for needs seconds, got %r" % (lineno, secs_s))
            import math as _math
            if not _math.isfinite(secs) or secs < 0 or secs > 86400:
                raise EsUsageError("line %d: for seconds out of range" % lineno)
            key, op, val = parse_condition(cond_s)
            step.update({"condition": cond_s.strip(), "key": key, "op": op,
                         "expected": val, "seconds": secs})
        steps.append(step)
    return steps


# --------------------------------------------------------------------------
# runner
# --------------------------------------------------------------------------

def _scrub_cond(cond_s: str, key: str, op: str, expected: str) -> str:
    # the script literal in the condition follows the same echo rule; only
    # booleans/numbers may stay under a key that is not an unsafe leaf
    plain = expected.lower() in ("true", "false") or _as_num(expected) is not None
    unsafe = any(s in key.casefold() for s in _ECHO_UNSAFE_SUFFIXES)
    if _secret_key(key) or _contact_key(key) or unsafe or (
            not plain and _dev_echo(expected, key) == REDACTED):
        return "%s%s%s" % (key, op, REDACTED)
    return scrub_text(cond_s)


_ECHO_UNSAFE_SUFFIXES = (".text", ".value", "remotenumber", "remotename",
                         "peerlabel", "peername", "contactname",
                         "contentdescription", "statedescription",
                         "lastregistererror")
# string echo is per leaf: nodes./accounts. carry free text (labels, errors...)
_ECHO_SAFE_KEY = re.compile(
    r"(call\.(state|direction)|session\.transport|accounts\.[^.]+\.registration|"
    r"nodes\.[^.]+\.(ref|role|kind|testtag|nodeid)|screen|tab|dialogstack(\.\d+)?)")


def _dev_echo(value: Any, key: str) -> Any:
    """firstDeviation expected/actual echo rule (seat C finding 1.2).

    Only allowlisted-leaf-shaped echoes reach the artifact: booleans as-is,
    numbers digit-masked (>=7-digit spans keep last 4), strings only when the
    condition key is not secret/contact-shaped and not an unsafe leaf
    (node text/value, remoteNumber/remoteName, peerLabel...). Everything else
    REDACTED: script literals and raw state values must not carry message
    texts, contact names or full numbers into the artifact.
    """
    kn = _norm(key)
    kd = key.strip().casefold()
    if _secret_key(key) or _contact_key(key):
        return REDACTED
    if any(kd.endswith(s) or s in kd for s in _ECHO_UNSAFE_SUFFIXES):
        return REDACTED
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        return mask_digits(str(value))
    if isinstance(value, str):
        if _ECHO_SAFE_KEY.fullmatch(kd):
            return scrub_value(value, key)
        return REDACTED
    if value is None:
        return None
    return REDACTED


FORBIDDEN_DOOR_WORDS = frozenset((
    "mode", "debug", "pair", "enroll", "telemetry", "enable", "disable",
    "emergency", "steve", "911", "dial", "secret", "credential",
    "api", "json",
))

# homoglyph lookalikes folded before tokenizing (seat C RISK #4): Cyrillic/dotless
# evasions of dial/pair/secret collapse to ascii so the word filter still catches them.
_CONFUSABLES = {
    "а": "a", "е": "e", "о": "o", "р": "p", "с": "c", "у": "y", "х": "x",
    "і": "i", "і́": "i", "ѕ": "s", "ј": "j", "ԁ": "d", "ԝ": "w", "ν": "v",
    "ı": "i", "ſ": "s", "ɑ": "a", "ɡ": "g", "ʀ": "r", "ᴛ": "t",
}


def _fold_confusables(text: str) -> str:
    out = []
    for ch in text:
        if ch in _CONFUSABLES:
            out.append(_CONFUSABLES[ch])
        else:
            out.append(ch)
    s = "".join(out)
    import unicodedata
    s = unicodedata.normalize("NFKC", s)
    s = "".join(c for c in unicodedata.normalize("NFKD", s)
                if not unicodedata.combining(c))
    return s.casefold()


def door_command_allowed(line: str) -> bool:
    folded = _fold_confusables(line)
    words = re.findall(r"[a-z0-9]+", folded)
    return not any(w in FORBIDDEN_DOOR_WORDS for w in words)


def _evidence(transport: Transport) -> Tuple[List[Any], Any]:
    """Best-effort post-failure evidence: it must never discard the verdict."""
    events: List[Any] = []
    state: Any = {}
    try:
        events = scrub(allowlist_events(transport.events()))[-20:]
        state = scrub(allowlist_state(transport.snapshot()))
    except (DoorNotReachable, NotImplementedError, OSError) as exc:
        print("es_run: evidence unavailable: %s" % scrub_text(str(exc)), file=sys.stderr)
    return events, state


def run_script(script_path: str, transport: Transport, clock: Clock,
               poll_interval: float = POLL_INTERVAL,
               result_dir: Optional[str] = None) -> Dict[str, Any]:
    with open(script_path, "r", encoding="utf-8") as fh:
        text = fh.read()
    steps = parse_script(text)
    if not steps:
        raise EsUsageError("script has no steps: %s" % script_path)
    check_door_lines(steps)
    result_dir = result_dir or os.path.dirname(os.path.abspath(script_path))
    os.makedirs(result_dir, exist_ok=True)
    repro = "python3 es_run.py run %s" % script_path
    verdict = "pass"
    first_dev = None
    events_before: List[Any] = []
    state_before: Dict[str, Any] = {}
    state_after: Dict[str, Any] = {}
    exit_code = 0

    for step in steps:
        kind = step["kind"]
        if kind in ("use", "act"):
            try:
                transport.dispatch(step["raw"])
            except DoorRefused as exc:
                verdict = "fail"
                exit_code = 1
                print("es_run: door refused: %s" % scrub_text(str(exc)), file=sys.stderr)
                first_dev = {
                    "step": step["no"],
                    "condition": "door refused action",
                    "expected": REDACTED,
                    "actual": REDACTED,
                    "at": round(clock.now(), 6),
                }
                events_before, state_after = _evidence(transport)
                break
            continue
        if kind == "note":
            continue
        key, op, expected = step["key"], step["op"], step["expected"]
        cond_s = step["condition"]
        secs = float(step["seconds"])
        start = clock.now()
        deadline = start + secs
        sb = scrub(allowlist_state(transport.snapshot()))
        state_before = sb
        if kind == "expect":
            ok = False
            last_actual: Any = None
            bo = PollBackoff(poll_interval)
            while True:
                snap = transport.snapshot()
                ok, last_actual = condition_holds(snap, key, op, expected)
                if ok:
                    break
                now = clock.now()
                if now >= deadline - 1e-9:
                    break
                bo.sleep(clock, deadline - now)
            if not ok:
                verdict = "timeout"
                exit_code = 1
                first_dev = {
                    "step": step["no"],
                    "condition": _scrub_cond(cond_s, key, op, expected),
                    "expected": _dev_echo(expected, key),
                    "actual": _dev_echo(last_actual, key),
                    "at": round(clock.now(), 6),
                }
                events_before, state_after = _evidence(transport)
                break
        else:  # assert
            failed = False
            first_bad: Tuple[Any, float] = (None, 0.0)
            bo = PollBackoff(poll_interval)
            while True:
                snap = transport.snapshot()
                ok, actual = condition_holds(snap, key, op, expected)
                if not ok:
                    failed = True
                    first_bad = (actual, clock.now())
                    break
                now = clock.now()
                if now >= deadline - 1e-9:
                    break
                bo.sleep(clock, deadline - now)
            if failed:
                verdict = "fail"
                exit_code = 1
                first_dev = {
                    "step": step["no"],
                    "condition": _scrub_cond(cond_s, key, op, expected),
                    "expected": _dev_echo(expected, key),
                    "actual": _dev_echo(first_bad[0], key),
                    "at": round(first_bad[1], 6),
                }
                events_before, state_after = _evidence(transport)
                break

    if verdict == "pass":
        state_after = scrub(allowlist_state(transport.snapshot()))
        events_before = scrub(allowlist_events(transport.events()))[-20:]

    try:
        snap = transport.snapshot()
    except (DoorNotReachable, NotImplementedError, OSError):
        if verdict == "pass":
            raise
        snap = {}
    result: Dict[str, Any] = {
        "schema": SCHEMA,
        "verdict": verdict,
        "repro": repro,
        "firstDeviation": first_dev,
        "eventsBefore": events_before,
        "stateBefore": scrub(state_before) if state_before else {},
        "stateAfter": scrub(state_after) if state_after else {},
    }
    figs = scrub(figure_map(snap))
    for fig in ("sipFigures", "mediaFigures"):
        if figs.get(fig):
            result[fig] = figs[fig]
    return result, exit_code


# --------------------------------------------------------------------------
# result writer
# --------------------------------------------------------------------------

def write_results(result: Dict[str, Any], result_dir: str, script_path: str) -> None:
    os.makedirs(result_dir, exist_ok=True)
    rj = os.path.join(result_dir, "result.json")
    with open(rj, "w", encoding="utf-8") as fh:
        json.dump(result, fh, indent=2, ensure_ascii=False, default=str)
        fh.write("\n")
    lines: List[str] = []
    lines.append(str(result.get("verdict", "usage-error")))
    lines.append("repro: %s" % result.get("repro", ""))
    lines.append("schema: %s" % result.get("schema", SCHEMA))
    fd = result.get("firstDeviation")
    if fd:
        lines.append("firstDeviation: step=%s condition=%s expected=%s actual=%s at=%s" % (
            fd.get("step"), fd.get("condition"), fd.get("expected"), fd.get("actual"), fd.get("at")))
    else:
        lines.append("firstDeviation: none")
    evs = result.get("eventsBefore") or []
    lines.append("eventsBefore: %d (scrubbed)" % len(evs))
    for ev in evs[:20]:
        lines.append("  event: %s" % json.dumps(ev, ensure_ascii=False, default=str)[:300])
    lines.append("stateBefore: %s" % json.dumps(result.get("stateBefore") or {}, ensure_ascii=False, default=str)[:300])
    lines.append("stateAfter: %s" % json.dumps(result.get("stateAfter") or {}, ensure_ascii=False, default=str)[:300])
    for fig in ("sipFigures", "mediaFigures"):
        if result.get(fig) is not None:
            lines.append("%s: %s" % (fig, json.dumps(result[fig], ensure_ascii=False, default=str)[:300]))
    rt = os.path.join(result_dir, "result.txt")
    with open(rt, "w", encoding="utf-8") as fh:
        fh.write("\n".join(lines[:39]) + "\n")  # docstring: <40-line result.txt


# --------------------------------------------------------------------------
# demo door scenario for examples
# --------------------------------------------------------------------------

DEFAULT_SCENARIO = [
    {"at": 0.0,
     "snapshot": {"line": "test", "line.status": "idle", "call.state": "none",
                  "transport.state": "ready", "sound.sent": "silent",
                  "telemetry": {"media": {"rtp": {"bytesSent": 0, "bytesReceived": 0,
                                                  "packetsLost": 0, "jitterMs": 0}}},
                  "session": {"active": False}},
     "events": []},
    {"at": 1.0,
     "snapshot": {"line": "test", "line.status": "connected", "call.state": "active",
                  "transport.state": "ready", "sound.sent": "silent",
                  "telemetry": {"media": {"rtp": {"bytesSent": 1200, "bytesReceived": 900,
                                                  "packetsLost": 1, "jitterMs": 3}}},
                  "session": {"active": True}},
     "events": [{"sequenceId": 1, "timestampMs": 1700000000000, "requestId": "r1",
                 "keyId": "k1", "transport": "ADB_LOOPBACK", "action": "call_place",
                 "outcome": "ACCEPTED", "durationMs": 12}]},
    {"at": 2.0,
     "snapshot": {"line": "test", "line.status": "connected", "call.state": "active",
                  "transport.state": "ready", "sound.sent": "silent",
                  "telemetry": {"media": {"rtp": {"bytesSent": 3400, "bytesReceived": 2100,
                                                  "packetsLost": 2, "jitterMs": 3,
                                                  "rttMs": 40}}},
                  "session": {"active": True}},
     "events": [{"sequenceId": 2, "timestampMs": 1700000001000, "requestId": "r2",
                 "keyId": "k1", "transport": "ADB_LOOPBACK", "action": "media.stats",
                 "outcome": "ACCEPTED", "durationMs": 5}]},
]


def main(argv: Optional[List[str]] = None, transport: Optional[Transport] = None,
         clock: Optional[Clock] = None) -> int:
    parser = argparse.ArgumentParser(prog="es_run.py",
                                    description="Step 0 script runner (scripts-only P0; drives scripts/es-remote CLI)")
    sub = parser.add_subparsers(dest="cmd")
    runp = sub.add_parser("run", help="run a .es script")
    runp.add_argument("file")
    runp.add_argument("--result-dir", default=None)
    runp.add_argument("--demo-fake", action="store_true",
                      help="offline-only demo: scripted FakeTransport door, never a door substitute (explicit opt-in)")
    runp.add_argument("--key", default=None,
                      help="enrolled es-remote key.json (default: es-remote's $ES_REMOTE_KEY lookup)")
    args = parser.parse_args(argv)
    if args.cmd != "run":
        parser.error("usage: python3 es_run.py run <file.es> [--result-dir DIR] [--key PATH] [--demo-fake]")
    # drop earlier results first: no exit path may leave a stale "pass" behind
    old_dir = args.result_dir or os.path.dirname(os.path.abspath(args.file))
    for name in ("result.json", "result.txt"):
        old = os.path.join(old_dir, name)
        try:
            if os.path.realpath(old) == os.path.realpath(args.file):
                raise OSError("script path collides with %s" % name)
            os.remove(old)
        except (FileNotFoundError, NotADirectoryError):
            pass
        except OSError as exc:
            print("es_run: usage error: cannot clear old result: %s" % scrub_text(str(exc)),
                  file=sys.stderr)
            return 2
    if transport is None:
        if args.demo_fake:
            clock = clock or FakeClock()
            transport = FakeTransport(DEFAULT_SCENARIO, clock)
            print("es_run: --demo-fake OFFLINE-ONLY scripted demo door "
                  "(no phone, door answers are scripted, never a door substitute)",
                  file=sys.stderr)
        else:
            if not door_reachable(key=args.key):
                print("es_run: no EvenSteven door reachable at %s:%d through es-remote ping "
                      "-- refusing to run. The default transport drives scripts/es-remote "
                      "(merged #507 door); pass --demo-fake only for the offline scripted demo "
                      "(no door answers are real). An enrolled key is needed: --key or "
                      "$ES_REMOTE_KEY." % (DOOR_HOST, DOOR_PORT),
                      file=sys.stderr)
                return 2
            clock = clock or RealClock()
            transport = EsRemoteCliTransport(key_path=args.key)
    if clock is None:
        clock = getattr(transport, "clock", None) or FakeClock()
    try:
        result, exit_code = run_script(args.file, transport, clock,
                                      result_dir=args.result_dir)
    except EsUsageError as exc:
        print("es_run: usage error: %s" % scrub_text(str(exc)), file=sys.stderr)
        rdir = args.result_dir or os.path.dirname(os.path.abspath(args.file)) or "."
        try:
            os.makedirs(rdir, exist_ok=True)
            write_results({"schema": SCHEMA, "verdict": "usage-error",
                           "repro": "python3 es_run.py run %s" % args.file,
                           "firstDeviation": None, "eventsBefore": [],
                           "stateBefore": {}, "stateAfter": {}}, rdir, args.file)
        except OSError:
            pass
        return 2
    except FileNotFoundError as exc:
        print("es_run: usage error: %s" % scrub_text(str(exc)), file=sys.stderr)
        rdir = args.result_dir or os.path.dirname(os.path.abspath(args.file)) or "."
        try:
            os.makedirs(rdir, exist_ok=True)
            write_results({"schema": SCHEMA, "verdict": "usage-error",
                           "repro": "python3 es_run.py run %s" % args.file,
                           "firstDeviation": None, "eventsBefore": [],
                           "stateBefore": {}, "stateAfter": {}}, rdir, args.file)
        except OSError:
            pass
        return 2
    except OSError as exc:  # IsADirectoryError/PermissionError on script path: usage error 2
        print("es_run: usage error: %s" % scrub_text(str(exc)), file=sys.stderr)
        return 2
    except NotImplementedError as exc:
        print("es_run: transport not available: %s" % scrub_text(str(exc)), file=sys.stderr)
        return 2
    except DoorNotReachable as exc:
        print("es_run: door not reachable: %s" % scrub_text(str(exc)), file=sys.stderr)
        return 2
    rdir = args.result_dir or os.path.dirname(os.path.abspath(args.file)) or "."
    write_results(result, rdir, args.file)
    return exit_code


if __name__ == "__main__":
    sys.exit(main())
