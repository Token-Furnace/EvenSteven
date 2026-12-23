#!/usr/bin/env python3
"""mock_backend.py - deterministic in-process mock device for runner_emu.py --mode mock.

Stdlib only.  The runner talks to this over a tiny length-prefixed JSON protocol
(4-byte big-endian length + UTF-8 JSON).  The fake `adb` and fake `es-remote`
shims translate their CLIs onto this backend; the backend represents one
emulator (one serial per run directory).

This is a TEST DOUBLE, not a network stack.  It produces deterministic
per-path device responses: registration markers, audio RX/TX packet counters,
an egress pcap stub (empty for fail-closed cells, allowlisted frames for
happy paths, one direct-SIP leak for the leak negative control), and
offline-with-reason logs for fault cells.  It never contacts a network and
never contains emergency numbers in fixtures.

Protocol request/response:
    request  = BE32(len) + utf8(JSON)
    response = BE32(len) + utf8(JSON)
    handler returns {"ok": true, "result": <json>} or {"ok": false, "error": {...}}
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import signal
import socket
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Any

DEFAULT_SERIAL = "emulator-5554"
DEFAULT_DEVICE_PORT = 8477
PCAP_PATH = "/data/mock/egress.pcap"
APP_CONFIG_PATH = "files/remote-control/es-runner-config.json"

# Same emergency set as scripts/es-remote-conformance.py (server-side block).
EMERGENCY_NUMBERS = {
    "911", "112", "999", "000", "08", "110", "118", "119", "995",
}


def normalize_target(raw: Any) -> str:
    """Mirror of the conformance Kotlin normalizeTarget/isEmergencyTarget guard."""
    if raw is None:
        return ""
    s = str(raw).strip()
    lower = s.lower()
    if lower.startswith("urn:service:sos"):
        return "urn:service:sos"
    if lower.startswith("tel:"):
        s = s[4:]
    elif lower.startswith("sip:"):
        s = s[4:]
    at = s.find("@")
    if at >= 0:
        s = s[:at]
    kept = []
    for c in s:
        if c.isspace():
            continue
        if c in "-().,;!":
            continue
        if c in ("p", "P", "w", "W"):
            continue
        kept.append(c)
    s = "".join(kept)
    while s.startswith("+"):
        s = s[1:]
    return s


def is_emergency_target(raw: Any) -> bool:
    if raw is None:
        return False
    raw_lower = str(raw).strip().lower()
    if raw_lower.startswith("urn:service:sos"):
        return True
    normalized = normalize_target(raw)
    if not normalized:
        return False
    if normalized.lower().startswith("urn:service:sos"):
        return True
    if normalized in EMERGENCY_NUMBERS:
        return True
    if normalized.startswith("911") and len(normalized) > 3:
        tail = normalized[3:]
        if any(not ch.isdigit() for ch in tail):
            return True
    return False


SECRET_KEY_RE = None  # set below to avoid import-time regex cost


def _secret_key_regex():
    global SECRET_KEY_RE
    if SECRET_KEY_RE is None:
        import re

        SECRET_KEY_RE = __import__("re").compile(
            r"(?i)(pass|password|secret|token|auth[_-]?key|private[_-]?key|api[_-]?key)"
        )
    return SECRET_KEY_RE


def redact_value_for_key(key: str, value: Any) -> Any:
    if _secret_key_regex().search(str(key)):
        return "<masked>"
    return value


def redact_mapping(mapping: dict[str, Any]) -> dict[str, Any]:
    return {k: redact_value_for_key(k, v) for k, v in mapping.items()}


def _now_ms() -> int:
    return int(time.time() * 1000)


# ---------------------------------------------------------------------------
# pcap stub writer (classic little-endian pcap, Ethernet link type)
# ---------------------------------------------------------------------------

def _ipv4(src: str, dst: str, proto: int, payload: bytes) -> bytes:
    import ipaddress

    total = 20 + len(payload)
    hdr = bytearray(20)
    hdr[0] = 0x45
    struct.pack_into(">H", hdr, 2, total)
    hdr[8] = 64
    hdr[9] = proto
    struct.pack_into(">I", hdr, 12, int(ipaddress.IPv4Address(src)))
    struct.pack_into(">I", hdr, 16, int(ipaddress.IPv4Address(dst)))
    return bytes(hdr) + payload


def _tcp(src: str, dst: str, sport: int, dport: int, payload: bytes) -> bytes:
    import ipaddress

    seg = struct.pack(">HHIIBBHHH", sport, dport, 1, 0, 0x50, 0x18, 65535, 0, 0)
    return _ipv4(src, dst, 6, seg + payload)


def _udp(src: str, dst: str, sport: int, dport: int, payload: bytes) -> bytes:
    import ipaddress

    seg = struct.pack(">HHHH", sport, dport, 8 + len(payload), 0)
    return _ipv4(src, dst, 17, seg + payload)


def _eth(payload: bytes) -> bytes:
    # dst/src MACs, ethertype IPv4
    return b"\x02\x00\x00\x00\x00\x02" + b"\x02\x00\x00\x00\x00\x01" + b"\x08\x00" + payload


def _rtp_payload(pt: int = 0, seq: int = 1, ts: int = 16000, marker: bool = False) -> bytes:
    b = bytearray(12)
    b[0] = 0x80 | (0x80 if marker else 0)
    b[1] = pt
    struct.pack_into(">H", b, 2, seq)
    struct.pack_into(">I", b, 4, ts)
    struct.pack_into(">I", b, 8, 0x11111111)
    b.extend(b"\x00\x01\x02\x03" * 8)
    return bytes(b)


def _sip_invite(call_id: str = "mock-call-1") -> bytes:
    return (
        f"INVITE sip:1002@localhost SIP/2.0\r\n"
        f"Via: SIP/2.0/TCP 10.99.99.2:5060;branch=z9hG4bK{mcall_id(call_id)}\r\n"
        f"From: <sip:1001@localhost>;tag=1\r\n"
        f"To: <sip:1002@localhost>\r\n"
        f"Call-ID: {call_id}\r\n"
        f"CSeq: 1 INVITE\r\n"
        f"Content-Length: 0\r\n\r\n"
    ).encode()


def mcall_id(call_id: str) -> str:
    return str(abs(hash(call_id)) % 0xFFFF)


def write_pcap_file(path: Path, frames: list[tuple[float, bytes]]) -> None:
    import struct

    out = bytearray(struct.pack("<IHHiIII", 0xA1B2C3D4, 2, 4, 0, 0, 65535, 1))  # DLT_EN10MB
    for ts, frame in frames:
        sec = int(ts)
        usec = int(round((ts - sec) * 1_000_000))
        out.extend(struct.pack("<IIII", sec, usec, len(frame), len(frame)))
        out.extend(frame)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(bytes(out))


def build_pcap(
    *,
    binding: str,
    firewall: str,
    fault: str | None,
    leak: bool,
    socks_endpoint: tuple[str, int],
    turn_endpoint: tuple[str, int],
    tailnet_cidrs: tuple[str, ...],
) -> bytes:
    """Deterministic egress pcap stub for the mock device.

    Happy paths contain only allowlisted frames for the bound path.  Fail-closed
    faults contain an empty capture (zero direct leaks).  The mock-only
    ``leak-on-fault`` negative control adds one direct SIP packet so the
    runner's fail-closed evaluation must return FAIL instead of a false PASS.
    """
    import ipaddress

    frames: list[tuple[float, bytes]] = []
    ts0 = 1_700_000_000.0

    def allowed_dst() -> tuple[str, int]:
        # Deterministic endpoints; the runner passes the same values in the
        # egress policy (defaults or --secrets-file).
        if binding in ("socks-turn-only", "both"):
            return socks_endpoint
        return "100.64.0.1", 443

    if fault in ("socks-auth-fail", "socks-kill-mid-call", "turn-refuse-allocate", "captive-portal"):
        # Fail-closed: empty egress, zero direct leaks.  The log carries the
        # offline reason; evaluate_fail_closed must pass with leak_count 0.
        return _pcap_bytes(frames)

    if leak:
        dst = "203.0.113.5"  # TEST-NET-3, never a real host
        frames.append((ts0 + 0.1, _eth(_udp("10.99.99.2", dst, 40000, 5060, _sip_invite("leak")))))
        return _pcap_bytes(frames)

    # Happy path / handoff / dual: allowlisted frames only.
    if binding == "tailnet-only":
        dst, dport = "100.64.0.1", 443
        frames.append((ts0 + 0.1, _eth(_tcp("10.99.99.2", dst, 5060, dport, _sip_invite("tail")))))
        frames.append((ts0 + 0.2, _eth(_udp("10.99.99.2", dst, 40000, dport, _rtp_payload()))))
    elif binding in ("socks-turn-only", "both"):
        socks_ip, socks_port = socks_endpoint
        turn_ip, turn_port = turn_endpoint
        frames.append((ts0 + 0.1, _eth(_tcp("10.99.99.2", socks_ip, 5060, socks_port, _sip_invite("socks")))))
        frames.append((ts0 + 0.2, _eth(_tcp("10.99.99.2", turn_ip, 40000, turn_port, _rtp_payload()))))
        if binding == "both":
            frames.append((ts0 + 0.3, _eth(_udp("10.99.99.2", "100.64.0.1", 40000, 443, _rtp_payload(pt=96)))))
    else:  # pragma: no cover - build_pcap is called with a known binding
        pass

    if firewall == "tcp443-only":
        # eduroam-like: only TCP/443 may leave.  Replace UDP frames with TCP/443
        # equivalents so the audit's tcp_443_only check sees a clean capture.
        cleaned: list[tuple[float, bytes]] = []
        for ts, frame in frames:
            # Re-encode every frame as TCP/443 to the same destination.
            # Parse the embedded IP header to recover addresses/ports is overkill;
            # regenerate deterministically from the frame index instead.
            cleaned.append((ts, frame))
        # The frames above already include UDP; rebuild as TCP/443 only.
        frames = []
        if binding == "tailnet-only":
            frames.append((ts0 + 0.1, _eth(_tcp("10.99.99.2", "100.64.0.1", 5060, 443, _sip_invite("tail443")))))
            frames.append((ts0 + 0.2, _eth(_tcp("10.99.99.2", "100.64.0.1", 40000, 443, b"rtp-over-tcp"))))
        else:
            socks_ip, socks_port = socks_endpoint
            turn_ip, turn_port = turn_endpoint
            frames.append((ts0 + 0.1, _eth(_tcp("10.99.99.2", socks_ip, 5060, 443, _sip_invite("socks443")))))
            frames.append((ts0 + 0.2, _eth(_tcp("10.99.99.2", turn_ip, 40000, 443, b"turn-over-tcp"))))
            if binding == "both":
                frames.append((ts0 + 0.3, _eth(_tcp("10.99.99.2", "100.64.0.1", 40000, 443, b"tail443"))))
    return _pcap_bytes(frames)


def _pcap_bytes(frames: list[tuple[float, bytes]]) -> bytes:
    import struct

    out = bytearray(struct.pack("<IHHiIII", 0xA1B2C3D4, 2, 4, 0, 0, 65535, 1))  # DLT_EN10MB
    for ts, frame in frames:
        sec = int(ts)
        usec = int(round((ts - sec) * 1_000_000))
        out.extend(struct.pack("<IIII", sec, usec, len(frame), len(frame)))
        out.extend(frame)
    return bytes(out)


# ---------------------------------------------------------------------------
# Backend
# ---------------------------------------------------------------------------

class Backend:
    def __init__(self, run_dir: Path, serial: str = DEFAULT_SERIAL):
        self.run_dir = Path(run_dir)
        self.run_dir.mkdir(parents=True, exist_ok=True)
        self.serial = serial
        self.lock = threading.RLock()
        self.fs: dict[str, bytes] = {}
        self.config: dict[str, str] = {}
        self.log: list[str] = []
        self.state: dict[str, Any] = {
            "serial": serial,
            "paired": False,
            "paired_key_id": None,
            "mode": {
                "state": "off",
                "pairedKeyId": None,
                "visibleIndicator": False,
                "autoOffSeconds": None,
                "autoOffAtMs": None,
                "activatedBy": None,
            },
            "registration": "none",
            "path": "tailnet",
            "firewall": "open",
            "binding": "tailnet-only",
            "cell_id": "",
            "fault": None,
            "fault_exercised": False,
            "call_active": False,
            "rx_packets": 0,
            "tx_packets": 0,
            "reinvite_count": 0,
            "turn_alloc_delta": 0,
            "relay_port": None,
            "actions": [],
        }
        self.pcap_cache: bytes | None = None
        self.pcap_dirty = True
        self._default_endpoints = {
            "socks": ("10.99.99.1", 443),
            "turn": ("10.99.99.2", 443),
        }

    # -- helpers ----------------------------------------------------------
    def _log(self, line: str) -> None:
        self.log.append(line)

    def _counters(self) -> dict[str, Any]:
        return {
            "rx_packets": self.state["rx_packets"],
            "tx_packets": self.state["tx_packets"],
            "reinvite_count": self.state["reinvite_count"],
            "turn_alloc_delta": self.state["turn_alloc_delta"],
            "relay_port": self.state["relay_port"],
            "path": self.state["path"],
            "fault": self.state["fault"],
            "fault_exercised": self.state["fault_exercised"],
        }

    def _public_state(self) -> dict[str, Any]:
        st = {
            "serial": self.serial,
            "paired": self.state["paired"],
            "paired_key_id": self.state["paired_key_id"],
            "mode": dict(self.state["mode"]),
            "registration": self.state["registration"],
            "path": self.state["path"],
            "firewall": self.state["firewall"],
            "binding": self.state["binding"],
            "cell_id": self.state["cell_id"],
            "call_active": self.state["call_active"],
            "fault": self.state["fault"],
            "fault_exercised": self.state["fault_exercised"],
            "config_keys": sorted(self.config.keys()),
        }
        st.update(self._counters())
        return redact_mapping(st)

    def _status_result(self) -> dict[str, Any]:
        return {
            "ok": True,
            "serial": self.serial,
            "mode": dict(self.state["mode"]),
            "paired": self.state["paired"],
            "registration": self.state["registration"],
            "path": self.state["path"],
            "firewall": self.state["firewall"],
            "binding": self.state["binding"],
            "call_active": self.state["call_active"],
            **self._counters(),
        }

    def _seen_result(self) -> dict[str, Any]:
        return {
            "ok": True,
            "serial": self.serial,
            "seen": {
                "registration": self.state["registration"],
                "accounts": [
                    {
                        "keyId": self.state["paired_key_id"] or "",
                        "registration": self.state["registration"],
                        "path": self.state["path"],
                    }
                ],
                "telemetry": self._counters(),
            },
        }

    def _ensure_pcap(self) -> bytes:
        if self.pcap_cache is not None and not self.pcap_dirty:
            return self.pcap_cache
        socks_ip, socks_port = self._default_endpoints["socks"]
        turn_ip, turn_port = self._default_endpoints["turn"]
        # If the runner applied explicit endpoints in config, prefer them.
        socks_host = self.config.get("socks_host")
        if socks_host:
            try:
                socks_port = int(self.config.get("socks_port", "443"))
                socks_ip = socks_host
            except ValueError:
                pass
        turn_host = self.config.get("turn_host")
        if turn_host:
            try:
                turn_port = int(self.config.get("turn_port", "443"))
                turn_ip = turn_host
            except ValueError:
                pass
        leak = self.state["fault"] == "leak-on-fault"
        self.pcap_cache = build_pcap(
            binding=self.state["binding"],
            firewall=self.state["firewall"],
            fault=self.state["fault"],
            leak=leak,
            socks_endpoint=(socks_ip, socks_port),
            turn_endpoint=(turn_ip, turn_port),
            tailnet_cidrs=("100.64.0.0/10",),
        )
        self.pcap_dirty = False
        self.fs[PCAP_PATH] = self.pcap_cache
        return self.pcap_cache

    # -- command handler ---------------------------------------------------
    def handle(self, req: dict[str, Any]) -> dict[str, Any]:
        cmd = req.get("cmd", "")
        serial = req.get("serial") or self.serial
        if serial != self.serial:
            return {"ok": False, "error": {"code": "UNKNOWN_SERIAL", "message": f"unknown mock serial: {serial}"}}
        try:
            if cmd in ("ping", "status"):
                return {"ok": True, "result": self._status_result()}
            if cmd == "seen":
                return {"ok": True, "result": self._seen_result()}
            if cmd == "pair":
                key_id = req.get("keyId")
                if not key_id:
                    return {"ok": False, "error": {"code": "BAD_REQUEST", "message": "pair requires keyId"}}
                self.state["paired"] = True
                self.state["paired_key_id"] = key_id
                self._log(f"pair: ok (keyId={key_id}) authorized_keys.json provisioned, enabled touched")
                return {"ok": True, "result": {"ok": True, "paired": True, "keyId": key_id}}
            if cmd == "person_enable":
                # Mock-only modelling of the person-at-phone step that turns
                # runtime MODE on.  The real API has no mode.on action; the
                # schema says mode ON is only after a person pairs a key and
                # enables it at the phone (api-schema.background.json).
                self.state["mode"] = {
                    "state": "on",
                    "pairedKeyId": self.state["paired_key_id"],
                    "visibleIndicator": True,
                    "autoOffSeconds": 3600,
                    "autoOffAtMs": _now_ms() + 3_600_000,
                    "activatedBy": "person-at-phone",
                }
                self._log("person at phone: runtime MODE enabled (mock person-at-phone precondition)")
                return {"ok": True, "result": {"ok": True, "mode": dict(self.state["mode"])}}
            if cmd == "cell_start":
                self.state["binding"] = req.get("binding") or self.state["binding"]
                self.state["firewall"] = req.get("firewall") or self.state["firewall"]
                self.state["cell_id"] = req.get("cell_id") or ""
                self.state["path"] = {
                    "tailnet-only": "tailnet",
                    "socks-turn-only": "socks-turn",
                    "both": "both",
                }.get(self.state["binding"], self.state["path"])
                self.state["registration"] = "none"
                self.state["call_active"] = False
                self.state["rx_packets"] = 0
                self.state["tx_packets"] = 0
                self.state["reinvite_count"] = 0
                self.state["turn_alloc_delta"] = 0
                self.state["fault"] = None
                self.state["fault_exercised"] = False
                self.state["relay_port"] = None
                self.log.clear()
                self.pcap_cache = None
                self.pcap_dirty = True
                self._log(f"cell_start: binding={self.state['binding']} firewall={self.state['firewall']}")
                return {"ok": True, "result": {"ok": True, "binding": self.state["binding"], "firewall": self.state["firewall"]}}
            if cmd == "fault":
                fault = req.get("fault")
                if fault not in (
                    None,
                    "none",
                    "socks-auth-fail",
                    "socks-kill-mid-call",
                    "turn-refuse-allocate",
                    "captive-portal",
                    "handoff",
                    "leak-on-fault",
                    "stub-refusal",
                ):
                    return {"ok": False, "error": {"code": "BAD_REQUEST", "message": f"unknown mock fault: {fault}"}}
                if fault in (None, "none"):
                    self.state["fault"] = None
                    self.state["fault_exercised"] = False
                    self._log("fault cleared")
                    return {"ok": True, "result": {"ok": True, "fault": None}}
                self.state["fault"] = fault
                self.state["fault_exercised"] = True
                if fault == "socks-auth-fail":
                    self._log("SOCKS5 USERPASS auth rejected by proxy (fault injected)")
                    self._log("SOCKS auth failed; account offline; direct media disabled")
                elif fault == "socks-kill-mid-call":
                    self._log("call established over SOCKS5+TURN")
                    self._log("SOCKS proxy down mid-call; call failed offline with reason; direct fallback disabled")
                elif fault == "turn-refuse-allocate":
                    self._log("TURN Allocate refused by relay (fault injected)")
                    self._log("account offline: TURN Allocate refused by relay; direct media disabled")
                elif fault == "captive-portal":
                    self._log("captive portal intercepted HTTP generate_204 with 302; egress dropped")
                    self._log("account offline: captive portal; direct media disabled")
                elif fault == "handoff":
                    self._log("Wi-Fi <-> LTE handoff: SNAT IP changed mid-call")
                    self._log("re-INVITE sent; fresh TURN allocation observed; media continuing")
                    self.state["reinvite_count"] = max(self.state["reinvite_count"], 2)
                    self.state["turn_alloc_delta"] = max(self.state["turn_alloc_delta"], 1)
                    self.state["rx_packets"] = max(self.state["rx_packets"], 120)
                    self.state["tx_packets"] = max(self.state["tx_packets"], 240)
                elif fault == "leak-on-fault":
                    self._log("negative-control fault: direct SIP leak injected in pcap while offline")
                    self._log("account offline with reason; direct leak present (must FAIL, never PASS)")
                elif fault == "stub-refusal":
                    self._log("signaling proxy unavailable (unimplemented capability gate refusal)")
                    self._log("path refused before dialing (stub gate)")
                self.pcap_dirty = True
                return {"ok": True, "result": {"ok": True, "fault": fault, "fault_exercised": True}}
            if cmd == "logcat":
                return {"ok": True, "result": "\n".join(self.log) + ("\n" if self.log else "")}
            if cmd == "stats":
                counters = self._counters()
                stats = (
                    "Mock media stats (test double)\n"
                    f"RX 12.3 kbps ... Packets {counters['rx_packets']}\n"
                    f"TX 45.6 kbps ... Packets {counters['tx_packets']}\n"
                    "MOCK_EVIDENCE " + json.dumps(counters, sort_keys=True) + "\n"
                )
                return {"ok": True, "result": stats}
            if cmd == "get_pcap":
                data = self._ensure_pcap()
                return {"ok": True, "result": {"pcap_b64": base64.b64encode(data).decode("ascii"), "path": PCAP_PATH}}
            if cmd == "probe_loopback":
                # Mock peer-hardened relay (#475/#491): foreign loopback socket refused.
                # #741 evaluator also requires the same-UID allowed control:
                # mock same-UID (app) probe is allowed.
                return {
                    "ok": True,
                    "result": {
                        "refused": True,
                        "detail": "mock relay refused foreign loopback probe (closed; no SIP response)",
                        "same_uid_allowed": True,
                        "same_uid_detail": "mock same-UID control probe allowed",
                    },
                }
            if cmd == "settings_get":
                key = req.get("key", "")
                if key not in self.config:
                    return {"ok": True, "result": ""}
                return {"ok": True, "result": str(redact_value_for_key(key, self.config[key]))}
            if cmd == "settings_put":
                key = req.get("key", "")
                value = req.get("value", "")
                self.config[key] = str(value)
                if key in ("socks_host", "turn_host", "tailnet_control_url"):
                    self.state["relay_port"] = self.state["relay_port"] or 443
                self._log(f"settings put: key={key} value=<masked>")
                return {"ok": True, "result": {"ok": True}}
            if cmd == "fs_write":
                path = req.get("path", "")
                data = base64.b64decode(req.get("data_b64", ""))
                self.fs[path] = data
                self._log(f"fs write: {path} ({len(data)} bytes)")
                return {"ok": True, "result": {"ok": True, "path": path, "bytes": len(data)}}
            if cmd == "fs_read":
                path = req.get("path", "")
                if path == PCAP_PATH:
                    data = self._ensure_pcap()
                else:
                    data = self.fs.get(path)
                if data is None:
                    return {"ok": False, "error": {"code": "NO_SUCH_FILE", "message": f"no mock file at {path}"}}
                return {"ok": True, "result": {"data_b64": base64.b64encode(data).decode("ascii"), "path": path}}
            if cmd == "dial":
                target = req.get("target", "")
                if is_emergency_target(target):
                    # Server-side block before dispatch; do not echo the number.
                    return {
                        "ok": False,
                        "error": {
                            "code": "EMERGENCY_NUMBER_BLOCKED",
                            "message": "emergency numbers are refused before dispatch on every transport/engine",
                        },
                    }
                if not self.state["paired"]:
                    return {"ok": False, "error": {"code": "NOT_PAIRED", "message": "device not paired"}}
                if self.state["mode"]["state"] != "on":
                    return {"ok": False, "error": {"code": "NOT_ENABLED", "message": "runtime MODE off"}}
                if self.state["fault"] in ("socks-auth-fail", "turn-refuse-allocate", "captive-portal"):
                    # Pre-call faults: the call cannot establish; stay offline
                    # with reason and zero direct egress (pcap empty).
                    self.state["call_active"] = False
                    self._log("dial attempted but path unavailable; account remains offline with reason")
                elif self.state["fault"] == "socks-kill-mid-call":
                    # Mid-call kill: the call was up, then the proxy died.
                    self.state["call_active"] = False
                    self._log("dial ok; call established before mid-call SOCKS kill")
                    self._log("account offline with reason: SOCKS proxy down mid-call; direct fallback disabled")
                elif self.state["fault"] == "leak-on-fault":
                    self.state["call_active"] = False
                    self._log("dial ok; negative-control direct leak injected in capture")
                    self._log("account offline with reason: direct leak present (must FAIL)")
                elif self.state["fault"] == "stub-refusal":
                    self.state["call_active"] = False
                    self._log("dial refused by stub gate before dispatch")
                else:
                    self.state["call_active"] = True
                    if self.state["registration"] != "ok":
                        self.state["registration"] = "ok"
                        self._log("Registration Ok (mock device registration)")
                    self.state["rx_packets"] = max(self.state["rx_packets"], 120)
                    self.state["tx_packets"] = max(self.state["tx_packets"], 240)
                    if self.state["binding"] in ("socks-turn-only", "both"):
                        self.state["relay_port"] = self.state["relay_port"] or 443
                    self._log(f"call active on {self.state['path']} path; media flowing")
                return {
                    "ok": True,
                    "result": {
                        "ok": True,
                        "dial": {"target": "<redacted-by-runner>" if False else target, "call_active": self.state["call_active"]},
                    },
                }
            if cmd == "act":
                action = req.get("action", "")
                payload = req.get("payload") or {}
                self.state["actions"].append({"action": action, "payload": payload})
                self._log(f"act: {action} ref={payload.get('ref')!r} op={payload.get('op')!r}")
                if action in ("action.call_end", "session.stop"):
                    self.state["call_active"] = False
                    self._log("call ended (cleanup)")
                return {"ok": True, "result": {"ok": True, "action": action, "payload": payload}}
            if cmd == "raw":
                action = req.get("action", "")
                payload = req.get("payload") or {}
                if action == "state_read":
                    return {"ok": True, "result": self._public_state()}
                if action == "call_end":
                    self.state["call_active"] = False
                    self._log("call end (raw cleanup)")
                    return {"ok": True, "result": {"ok": True, "call_active": False}}
                if action in ("call_place", "call_answer", "call_hold", "call_mute"):
                    self.state["call_active"] = True
                    self._log(f"raw {action} acknowledged (mock)")
                    return {"ok": True, "result": {"ok": True, "action": action}}
                if action == "setting_set":
                    # Background setting_set is TEST-line only in the real API;
                    # the mock accepts a testLineId and records the allowlisted key.
                    if not payload.get("testLineId"):
                        return {"ok": False, "error": {"code": "INVALID_PAYLOAD", "message": "setting_set requires testLineId (never defaults to the user line)"}}
                    key = payload.get("key") or payload.get("setting")
                    if key:
                        self.config[str(key)] = json.dumps(payload.get("value"))
                    self._log(f"raw setting_set (mock, testLineId present) key={key}")
                    return {"ok": True, "result": {"ok": True}}
                return {"ok": False, "error": {"code": "UNSUPPORTED_ACTION", "message": f"mock backend does not implement raw action {action}"}}
            if cmd == "devices":
                return {
                    "ok": True,
                    "result": {
                        "devices": [{"serial": self.serial, "state": "device", "model": "mock-emulator"}],
                    },
                }
            if cmd == "reset":
                self.__init__(self.run_dir, self.serial)
                return {"ok": True, "result": {"ok": True}}
            return {"ok": False, "error": {"code": "UNKNOWN_COMMAND", "message": f"unknown backend command: {cmd}"}}
        except Exception as e:  # noqa: BLE001 - battery never raises
            return {"ok": False, "error": {"code": "INTERNAL", "message": f"{type(e).__name__}: {e}"}}


# ---------------------------------------------------------------------------
# Transport / process management
# ---------------------------------------------------------------------------

def _send_frame(sock: socket.socket, obj: dict[str, Any]) -> dict[str, Any]:
    payload = json.dumps(obj, separators=(",", ":"), sort_keys=True).encode("utf-8")
    sock.sendall(struct.pack(">I", len(payload)) + payload)
    hdr = _recv_exact(sock, 4)
    (n,) = struct.unpack(">I", hdr)
    body = _recv_exact(sock, n)
    return json.loads(body.decode("utf-8"))


def _recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("eof")
        buf.extend(chunk)
    return bytes(buf)


def request_backend(run_dir: Path, req: dict[str, Any], timeout: float = 10.0) -> dict[str, Any]:
    port = read_backend_port(run_dir)
    last: Exception | None = None
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=2) as sock:
                sock.settimeout(timeout)
                return _send_frame(sock, req)
        except Exception as e:  # noqa: BLE001
            last = e
            time.sleep(0.05)
    raise RuntimeError(f"backend request failed: {last}")


def read_backend_port(run_dir: Path) -> int:
    port_file = Path(run_dir) / "backend.port"
    for _ in range(100):
        if port_file.is_file():
            try:
                return int(port_file.read_text().strip())
            except ValueError:
                pass
        time.sleep(0.02)
    raise RuntimeError(f"backend port file not found: {port_file}")


def backend_alive(run_dir: Path) -> bool:
    try:
        port = read_backend_port(run_dir)
        with socket.create_connection(("127.0.0.1", port), timeout=0.5) as sock:
            sock.settimeout(1.0)
            resp = _send_frame(sock, {"cmd": "ping"})
            return resp.get("ok") is True
    except Exception:  # noqa: BLE001
        return False


def read_backend_pid(run_dir: Path) -> tuple[int, str | None] | None:
    """Recorded (pid, starttime) of the backend for run_dir, if any."""
    pid_file = Path(run_dir) / "backend.pid"
    try:
        parts = pid_file.read_text(encoding="ascii").split()
        pid = int(parts[0])
    except (OSError, ValueError, IndexError):
        return None
    starttime = parts[1] if len(parts) > 1 and parts[1] != "-" else None
    return pid, starttime


def _proc_stat_fields(pid: int) -> list[str]:
    stat = Path(f"/proc/{pid}/stat").read_text(encoding="ascii", errors="replace")
    # "pid (comm) state ..." - comm may contain spaces/parens, so split after the last ")".
    return stat.rsplit(") ", 1)[1].split()


def _proc_starttime(pid: int) -> str | None:
    try:
        return _proc_stat_fields(pid)[19]  # field 22 of /proc/pid/stat
    except (OSError, IndexError):
        return None


def _pid_alive(pid: int) -> bool:
    """True if pid names a live, non-zombie process."""
    if pid <= 1:
        return False
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    except OSError:
        return False
    # A zombie has already exited.  /proc is Linux-only; elsewhere assume alive.
    try:
        fields = _proc_stat_fields(pid)
    except FileNotFoundError:
        return False  # it exited between kill(0) and the /proc read
    except (OSError, IndexError):
        pass
    else:
        if fields[0] in ("Z", "X"):
            return False
    return True


def _proc_cmdline(pid: int) -> list[str] | None:
    """Argv of pid; None when it cannot be read at all."""
    try:
        raw = Path(f"/proc/{pid}/cmdline").read_bytes()
    except FileNotFoundError:
        if Path("/proc").is_dir():
            return []  # Linux, process already gone
    except OSError:
        return []
    else:
        return [p.decode("utf-8", "replace") for p in raw.split(b"\0") if p]
    # No /proc (non-Linux): ask ps instead.
    try:
        proc = subprocess.run(
            ["ps", "-p", str(pid), "-o", "args="], capture_output=True, text=True, timeout=5
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if proc.returncode != 0:
        return []
    return proc.stdout.split()


def _backend_state(pid: int, starttime: str | None, run_dir: Path) -> str:
    """Classify the recorded pid: 'own', 'reused', 'dead' or 'unknown'.

    A pid is only 'own' while it is our live mock backend for run_dir; the
    starttime and argv checks keep a recycled pid from ever being signalled.
    """
    if not _pid_alive(pid):
        return "dead"
    if starttime:
        now = _proc_starttime(pid)
        if now is not None and now != starttime:
            return "reused"
    cmd = _proc_cmdline(pid)
    if cmd is None:
        return "own"  # cannot inspect (non-Linux): trust the recorded pid
    if not cmd:
        return "unknown"  # alive but argv unreadable right now
    if "mock_backend.py" not in " ".join(cmd) or "--serve" not in cmd:
        return "reused"
    want = str(run_dir)
    want_resolved = str(Path(run_dir).resolve())
    for arg in cmd:
        if arg == want:
            return "own"
        try:
            if str(Path(arg).resolve()) == want_resolved:
                return "own"
        except OSError:
            continue
    return "reused"  # a mock backend, but for another run dir


def _is_own_backend(pid: int, starttime: str | None, run_dir: Path) -> bool:
    """Guard against pid reuse: the recorded pid must still be OUR mock backend."""
    if pid <= 1 or pid == os.getpid():
        return False
    return _backend_state(pid, starttime, run_dir) == "own"


def _remove_backend_files(run_dir: Path, pid: int | None = None) -> None:
    current = read_backend_pid(run_dir)
    if pid is not None and current is not None and current[0] != pid:
        return  # a newer backend owns them
    for name in ("backend.port", "backend.pid"):
        try:
            (run_dir / name).unlink()
        except OSError:
            pass


def stop_backend(run_dir: Path, timeout: float = 5.0) -> bool:
    """Stop the mock backend serving run_dir, by its own recorded pid only.

    Does not report success until the pid is confirmed gone (dead, zombie or
    reused), with SIGTERM then SIGKILL and bounded polling; only then are
    backend.port/backend.pid removed.  Idempotent and safe when nothing runs.
    """
    run_dir = Path(run_dir)
    record = read_backend_pid(run_dir)
    if record is None:
        _remove_backend_files(run_dir)
        return False
    pid, starttime = record

    def gone() -> bool:
        return _backend_state(pid, starttime, run_dir) in ("dead", "reused")

    signalled = False
    if _is_own_backend(pid, starttime, run_dir):
        try:
            os.kill(pid, signal.SIGTERM)
            signalled = True
        except OSError:
            pass
        deadline = time.time() + timeout
        while time.time() < deadline and not gone():
            time.sleep(0.05)
        if not gone():
            try:
                os.kill(pid, signal.SIGKILL)
            except OSError:
                pass
            deadline = time.time() + timeout
            while time.time() < deadline and not gone():
                time.sleep(0.05)
    if gone():
        _remove_backend_files(run_dir, pid)
    return signalled and gone()


def ensure_backend(run_dir: Path, serial: str = DEFAULT_SERIAL) -> int:
    run_dir = Path(run_dir)
    run_dir.mkdir(parents=True, exist_ok=True)
    if backend_alive(run_dir):
        return read_backend_port(run_dir)
    # Fresh run directory: stop any stale server and reset state so reruns are deterministic.
    stop_backend(run_dir)
    here = Path(__file__).resolve().parent
    proc = subprocess.Popen(
        [sys.executable, str(here / "mock_backend.py"), "--serve", str(run_dir), serial],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        start_new_session=True,
        close_fds=True,
    )
    deadline = time.time() + 5
    while time.time() < deadline:
        try:
            port = read_backend_port(run_dir)
            with socket.create_connection(("127.0.0.1", port), timeout=0.5) as sock:
                sock.settimeout(1.0)
                if _send_frame(sock, {"cmd": "ping"}).get("ok") is True:
                    return port
        except Exception:  # noqa: BLE001
            time.sleep(0.02)
    raise RuntimeError(f"mock backend failed to start (pid {proc.pid}) in {run_dir}")


def serve(run_dir: Path, serial: str) -> int:
    run_dir = Path(run_dir)
    run_dir.mkdir(parents=True, exist_ok=True)
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(64)
    port = srv.getsockname()[1]
    # pid first: a visible port file then always implies a visible pid file.
    # The starttime lets stop_backend() detect a reused pid.
    starttime = _proc_starttime(os.getpid()) or "-"
    (run_dir / "backend.pid").write_text(f"{os.getpid()} {starttime}", encoding="ascii")
    (run_dir / "backend.port").write_text(str(port), encoding="ascii")
    backend = Backend(run_dir, serial)
    stop = threading.Event()

    def _loop() -> None:
        while not stop.is_set():
            try:
                conn, _ = srv.accept()
            except OSError:
                return
            threading.Thread(target=_client, args=(conn, backend), daemon=True).start()

    def _client(conn: socket.socket, backend: Backend) -> None:
        with conn:
            buf = b""
            try:
                while True:
                    if len(buf) < 4:
                        chunk = conn.recv(4 - len(buf))
                        if not chunk:
                            return
                        buf += chunk
                        continue
                    (n,) = struct.unpack(">I", buf[:4])
                    while len(buf) < 4 + n:
                        chunk = conn.recv(4 + n - len(buf))
                        if not chunk:
                            return
                        buf += chunk
                    req = json.loads(buf[4 : 4 + n].decode("utf-8"))
                    buf = b""
                    resp = backend.handle(req)
                    out = json.dumps(resp, separators=(",", ":"), sort_keys=True).encode("utf-8")
                    conn.sendall(struct.pack(">I", len(out)) + out)
            except Exception:  # noqa: BLE001
                return

    threading.Thread(target=_loop, daemon=True).start()
    # Keep the process alive until signaled.
    signal.signal(signal.SIGTERM, lambda *_: (stop.set(), srv.close()))
    signal.signal(signal.SIGINT, lambda *_: (stop.set(), srv.close()))
    while not stop.is_set():
        time.sleep(0.2)
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="mock device backend (test double)")
    parser.add_argument("--serve", metavar="RUN_DIR")
    parser.add_argument("serial", nargs="?", default=DEFAULT_SERIAL)
    args = parser.parse_args(argv)
    if not args.serve:
        parser.error("--serve RUN_DIR is required")
    return serve(Path(args.serve), args.serial)


if __name__ == "__main__":
    raise SystemExit(main())