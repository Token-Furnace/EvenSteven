"""Pure-Python pcap/pcapng leak auditor and media/verdict helpers (issue #481).

Zero external dependencies so it runs identically on mobileTux, VM132, VM133-141
(where ``tshark`` is absent), and GitHub Actions CI.
"""

from __future__ import annotations

from dataclasses import asdict, dataclass, field
import ipaddress
import json
import re
import struct
import sys
from pathlib import Path
from typing import Iterator, Sequence

# Link-layer types (DLT_*)
DLT_NULL = 0
DLT_EN10MB = 1
DLT_RAW = 101
DLT_LINUX_SLL = 113
DLT_RAW_ALT1 = 228
DLT_RAW_ALT2 = 229
DLT_LINUX_SLL2 = 276

# RFC 5389 / 8489 STUN magic cookie
STUN_MAGIC_COOKIE = b"\x21\x12\xa4\x42"
STUN_METHOD_BINDING = 0x0001
TURN_METHODS = frozenset({0x0003, 0x0004, 0x0006, 0x0007, 0x0008, 0x0009})

SIP_PREFIXES = (
    b"REGISTER ",
    b"INVITE ",
    b"ACK ",
    b"BYE ",
    b"CANCEL ",
    b"OPTIONS ",
    b"MESSAGE ",
    b"SUBSCRIBE ",
    b"NOTIFY ",
    b"REFER ",
    b"UPDATE ",
    b"PRACK ",
    b"INFO ",
    b"SIP/2.0 ",
)

_AUTH_HDR_RE = re.compile(
    r"(?i)\b((?:proxy-)?authorization)([=:\s]+)"
    r"(?:digest\s+[^\r\n]+|(?:basic|bearer)\s+[^\s,;\"'\r\n]+|[^\s,;\"'\r\n]+)"
)
_SECRET_RE = re.compile(
    r"(?i)\b(password|passwd|secret|token|auth[_-]?key|turn[_-]?key)"
    r"([=:\s]+)([^\s,;\"'\r\n]+)"
)

_UI_STATS_RE = re.compile(
    r"RX\s+[\d.]+\s*kbps.*?Packets\s+([\d,]+).*?TX\s+[\d.]+\s*kbps.*?Packets\s+([\d,]+)",
    re.IGNORECASE | re.DOTALL,
)
_PBX_STATS_RE = re.compile(
    r"\brx\s+(\d+)/\S+\s+lost\b.*?\btx\s+(\d+)/",
    re.IGNORECASE,
)

_IPV4_EXT_HDRS = frozenset({0, 43, 44, 60, 51})

IPNet = ipaddress.IPv4Network | ipaddress.IPv6Network
IPAddr = ipaddress.IPv4Address | ipaddress.IPv6Address


@dataclass(frozen=True)
class EndpointRule:
    """Allowlist entry matching a destination CIDR and optional protocol/port."""

    network: IPNet
    port: int | None = None
    proto: str | None = None  # "tcp", "udp", or None (any)

    @staticmethod
    def parse(spec: str, default_proto: str | None = None) -> "EndpointRule":
        """Parse ``ip[/prefix][:port][/proto]`` (supports ``[ipv6]:port``)."""
        raw = spec.strip()
        if not raw:
            raise ValueError("empty endpoint rule")
        proto = default_proto
        if raw.endswith("/tcp") or raw.endswith("/udp"):
            proto = raw[-3:].lower()
            raw = raw[:-4]
        port: int | None = None
        if raw.startswith("["):
            end = raw.find("]")
            if end < 0:
                raise ValueError(f"unterminated IPv6 endpoint: {spec}")
            host_part = raw[1:end]
            rest = raw[end + 1 :]
            if rest:
                if not rest.startswith(":"):
                    raise ValueError(f"bad IPv6 port suffix: {spec}")
                port = int(rest[1:])
        elif raw.count(":") == 1:
            host_part, port_str = raw.split(":", 1)
            port = int(port_str)
        else:
            host_part = raw
        if port is not None and not (1 <= port <= 65535):
            raise ValueError(f"port out of range: {spec}")
        net = ipaddress.ip_network(host_part, strict=False)
        return EndpointRule(network=net, port=port, proto=proto)

    def matches(self, ip: IPAddr, port: int | None, proto: str) -> bool:
        if ip.version != self.network.version or ip not in self.network:
            return False
        if self.proto is not None and proto != self.proto:
            return False
        if self.port is not None and port != self.port:
            return False
        return True


@dataclass(frozen=True)
class EgressPolicy:
    """Explicit allowlist and strict checks for emulator egress captures."""

    allowed_socks: tuple[EndpointRule, ...] = ()
    allowed_turn: tuple[EndpointRule, ...] = ()
    allowed_tailnet: tuple[EndpointRule, ...] = ()
    allowed_dns: tuple[EndpointRule, ...] = ()
    allowed_captive_portal: tuple[EndpointRule, ...] = ()
    source_ip: str | None = None
    tcp_443_only: bool = False
    allow_stun_binding_to_turn: bool = False
    ignore_link_local: bool = False

    def _matches_any(self, rules: Sequence[EndpointRule], ip: IPAddr, port: int | None, proto: str) -> bool:
        return any(rule.matches(ip, port, proto) for rule in rules)

    def is_turn(self, ip: IPAddr, port: int | None, proto: str) -> bool:
        return self._matches_any(self.allowed_turn, ip, port, proto)

    def is_socks(self, ip: IPAddr, port: int | None, proto: str) -> bool:
        return self._matches_any(self.allowed_socks, ip, port, proto)

    def is_tailnet(self, ip: IPAddr, port: int | None, proto: str) -> bool:
        return self._matches_any(self.allowed_tailnet, ip, port, proto)

    def is_dns_allowed(self, ip: IPAddr, port: int | None, proto: str) -> bool:
        return self._matches_any(self.allowed_dns, ip, port, proto)

    def is_portal_allowed(self, ip: IPAddr, port: int | None, proto: str) -> bool:
        return self._matches_any(self.allowed_captive_portal, ip, port, proto)

    def is_allowed(self, ip: IPAddr, port: int | None, proto: str) -> bool:
        return (
            self.is_socks(ip, port, proto)
            or self.is_turn(ip, port, proto)
            or self.is_tailnet(ip, port, proto)
            or self.is_portal_allowed(ip, port, proto)
        )


@dataclass(frozen=True)
class ParsedPacket:
    """Decoded IPv4/IPv6 transport packet from a capture file."""

    index: int
    ts: float
    src_ip: IPAddr
    dst_ip: IPAddr
    proto: str  # "tcp", "udp", "icmp", "icmpv6", or "ip:<num>"
    src_port: int | None
    dst_port: int | None
    payload: bytes
    is_fragment_tail: bool = False


@dataclass(frozen=True)
class LeakFinding:
    """One policy violation found in a capture."""

    packet_index: int
    category: str
    dst_ip: str
    dst_port: int | None
    proto: str
    detail: str

    def to_dict(self) -> dict[str, object]:
        return asdict(self)


@dataclass
class AuditReport:
    """Summary of auditing a capture against an EgressPolicy."""

    total_packets: int = 0
    audited_packets: int = 0
    allowed_packets: int = 0
    ignored_packets: int = 0
    counts_by_category: dict[str, int] = field(default_factory=dict)
    findings: list[LeakFinding] = field(default_factory=list)

    @property
    def clean(self) -> bool:
        return len(self.findings) == 0

    def to_dict(self) -> dict[str, object]:
        return {
            "clean": self.clean,
            "total_packets": self.total_packets,
            "audited_packets": self.audited_packets,
            "allowed_packets": self.allowed_packets,
            "ignored_packets": self.ignored_packets,
            "leak_count": len(self.findings),
            "counts_by_category": dict(self.counts_by_category),
            "findings": [f.to_dict() for f in self.findings[:100]],
        }


def iter_capture_packets(path: str | Path) -> Iterator[tuple[float, int, bytes]]:
    """Yield ``(timestamp, linktype, raw_frame)`` from a pcap or pcapng file."""
    data = Path(path).read_bytes()
    if len(data) < 4:
        raise ValueError("capture file too short")
    magic_be = struct.unpack_from(">I", data, 0)[0]
    if magic_be == 0x0A0D0D0A:
        yield from _iter_pcapng(data)
    else:
        yield from _iter_pcap(data)


def _iter_pcap(data: bytes) -> Iterator[tuple[float, int, bytes]]:
    if len(data) < 24:
        raise ValueError("pcap global header truncated")
    magic = data[:4]
    if magic == b"\xd4\xc3\xb2\xa1":
        endian, ts_div = "<", 1_000_000.0
    elif magic == b"\xa1\xb2\xc3\xd4":
        endian, ts_div = ">", 1_000_000.0
    elif magic == b"\x4d\x3c\xb2\xa1":
        endian, ts_div = "<", 1_000_000_000.0
    elif magic == b"\xa1\xb2\x3c\x4d":
        endian, ts_div = ">", 1_000_000_000.0
    else:
        raise ValueError(f"unsupported capture magic: {magic.hex()}")
    _magic, _vmaj, _vmin, _tz, _sig, _snap, linktype = struct.unpack_from(endian + "IHHiIII", data, 0)
    off = 24
    hdr_fmt = endian + "IIII"
    while off + 16 <= len(data):
        ts_sec, ts_sub, incl_len, _orig_len = struct.unpack_from(hdr_fmt, data, off)
        off += 16
        if off + incl_len > len(data):
            break
        yield ts_sec + ts_sub / ts_div, linktype, data[off : off + incl_len]
        off += incl_len


def _iter_pcapng(data: bytes) -> Iterator[tuple[float, int, bytes]]:
    off = 0
    endian = "<"
    ifaces: list[int] = []
    while off + 12 <= len(data):
        if off + 8 > len(data):
            break
        btype_probe = struct.unpack_from("<I", data, off)[0]
        if btype_probe == 0x0A0D0D0A:
            if off + 12 > len(data):
                break
            bom = data[off + 8 : off + 12]
            if bom == b"\x4d\x3c\x2b\x1a":
                endian = "<"
            elif bom == b"\x1a\x2b\x3c\x4d":
                endian = ">"
            else:
                raise ValueError(f"invalid pcapng byte-order magic: {bom.hex()}")
            ifaces = []
        btype, blen = struct.unpack_from(endian + "II", data, off)
        if blen < 12 or off + blen > len(data):
            break
        body = data[off + 8 : off + blen - 4]
        if btype == 0x00000001 and len(body) >= 8:
            linktype = struct.unpack_from(endian + "H", body, 0)[0]
            ifaces.append(linktype)
        elif btype == 0x00000006 and len(body) >= 20:
            iface_id, ts_hi, ts_lo, caplen, _origlen = struct.unpack_from(endian + "IIIII", body, 0)
            linktype = ifaces[iface_id] if iface_id < len(ifaces) else DLT_EN10MB
            ts = ((ts_hi << 32) | ts_lo) / 1_000_000.0
            frame = body[20 : 20 + caplen]
            if len(frame) == caplen:
                yield ts, linktype, frame
        elif btype == 0x00000003 and len(body) >= 4:
            linktype = ifaces[0] if ifaces else DLT_EN10MB
            yield 0.0, linktype, body[4:]
        off += blen


def _extract_ip_payload(linktype: int, frame: bytes) -> tuple[int, bytes] | None:
    if linktype == DLT_EN10MB:
        if len(frame) < 14:
            return None
        ethertype = struct.unpack_from(">H", frame, 12)[0]
        off = 14
        while ethertype in (0x8100, 0x88A8) and off + 4 <= len(frame):
            ethertype = struct.unpack_from(">H", frame, off + 2)[0]
            off += 4
        return ethertype, frame[off:]
    if linktype == DLT_LINUX_SLL:
        if len(frame) < 16:
            return None
        return struct.unpack_from(">H", frame, 14)[0], frame[16:]
    if linktype == DLT_LINUX_SLL2:
        if len(frame) < 20:
            return None
        return struct.unpack_from(">H", frame, 0)[0], frame[20:]
    if linktype in (DLT_RAW, DLT_RAW_ALT1, DLT_RAW_ALT2):
        if not frame:
            return None
        ver = frame[0] >> 4
        if ver == 4:
            return 0x0800, frame
        if ver == 6:
            return 0x86DD, frame
        return None
    if linktype == DLT_NULL:
        if len(frame) < 4:
            return None
        fam = struct.unpack_from("<I", frame, 0)[0]
        if fam == 2:
            return 0x0800, frame[4:]
        if fam in (24, 28, 30):
            return 0x86DD, frame[4:]
        return None
    return None


def decode_packet(index: int, ts: float, linktype: int, frame: bytes) -> ParsedPacket | None:
    """Decode one raw link-layer frame into a ParsedPacket (None for non-IP)."""
    extracted = _extract_ip_payload(linktype, frame)
    if extracted is None:
        return None
    ethertype, ip_bytes = extracted
    if ethertype == 0x0800:
        if len(ip_bytes) < 20:
            return None
        ihl = (ip_bytes[0] & 0x0F) * 4
        if ihl < 20 or ihl > len(ip_bytes):
            return None
        total_len = struct.unpack_from(">H", ip_bytes, 2)[0]
        end = min(len(ip_bytes), total_len) if total_len >= ihl else len(ip_bytes)
        frag_field = struct.unpack_from(">H", ip_bytes, 6)[0]
        is_frag_tail = (frag_field & 0x1FFF) != 0
        proto_num = ip_bytes[9]
        src_ip = ipaddress.IPv4Address(ip_bytes[12:16])
        dst_ip = ipaddress.IPv4Address(ip_bytes[16:20])
        l4 = ip_bytes[ihl:end]
    elif ethertype == 0x86DD:
        if len(ip_bytes) < 40:
            return None
        pay_len = struct.unpack_from(">H", ip_bytes, 4)[0]
        proto_num = ip_bytes[6]
        src_ip = ipaddress.IPv6Address(ip_bytes[8:24])
        dst_ip = ipaddress.IPv6Address(ip_bytes[24:40])
        end = min(len(ip_bytes), 40 + pay_len) if pay_len > 0 else len(ip_bytes)
        off = 40
        is_frag_tail = False
        for _ in range(8):
            if proto_num not in _IPV4_EXT_HDRS or off + 8 > end:
                break
            if proto_num == 44:  # Fragment header
                frag_off = struct.unpack_from(">H", ip_bytes, off + 2)[0]
                if (frag_off & 0xFFF8) != 0:
                    is_frag_tail = True
                proto_num = ip_bytes[off]
                off += 8
            elif proto_num == 51:  # AH
                hdr_len = (ip_bytes[off + 1] + 2) * 4
                proto_num = ip_bytes[off]
                off += hdr_len
            else:
                hdr_len = (ip_bytes[off + 1] + 1) * 8
                proto_num = ip_bytes[off]
                off += hdr_len
        l4 = ip_bytes[off:end]
    else:
        return None

    src_port: int | None = None
    dst_port: int | None = None
    payload = l4
    if proto_num == 6:
        proto = "tcp"
        if not is_frag_tail and len(l4) >= 20:
            src_port, dst_port = struct.unpack_from(">HH", l4, 0)
            doff = ((l4[12] >> 4) & 0x0F) * 4
            payload = l4[doff:] if 20 <= doff <= len(l4) else b""
    elif proto_num == 17:
        proto = "udp"
        if not is_frag_tail and len(l4) >= 8:
            src_port, dst_port, udp_len = struct.unpack_from(">HHH", l4, 0)
            udp_end = min(len(l4), udp_len) if udp_len >= 8 else len(l4)
            payload = l4[8:udp_end]
    elif proto_num == 1:
        proto = "icmp"
    elif proto_num == 58:
        proto = "icmpv6"
    else:
        proto = f"ip:{proto_num}"
    return ParsedPacket(
        index=index,
        ts=ts,
        src_ip=src_ip,
        dst_ip=dst_ip,
        proto=proto,
        src_port=src_port,
        dst_port=dst_port,
        payload=payload,
        is_fragment_tail=is_frag_tail,
    )


def parse_stun_method(payload: bytes) -> int | None:
    """Return the RFC 5389 12-bit STUN/TURN method if payload looks like STUN, else None."""
    if len(payload) < 20:
        return None
    if (payload[0] & 0xC0) != 0:
        return None
    if payload[4:8] != STUN_MAGIC_COOKIE:
        return None
    msg_len = struct.unpack_from(">H", payload, 2)[0]
    if msg_len % 4 != 0 or 20 + msg_len > len(payload) + 0:
        return None
    msg_type = struct.unpack_from(">H", payload, 0)[0]
    return (msg_type & 0x000F) | ((msg_type & 0x00E0) >> 1) | ((msg_type & 0x3E00) >> 2)


def _looks_like_sip(payload: bytes) -> bool:
    if not payload:
        return False
    return any(payload.startswith(prefix) for prefix in SIP_PREFIXES)


def _looks_like_rtp(payload: bytes) -> bool:
    if len(payload) < 12:
        return False
    if (payload[0] >> 6) != 2:
        return False
    pt = payload[1] & 0x7F
    # Exclude RTCP packet types (200..204 -> masked 72..76)
    if 72 <= pt <= 76:
        return False
    return (0 <= pt <= 34) or (96 <= pt <= 127)


def _is_link_local_noise(pkt: ParsedPacket) -> bool:
    if pkt.dst_ip.is_multicast or pkt.dst_ip.is_link_local:
        return True
    if pkt.dst_ip == ipaddress.IPv4Address("255.255.255.255"):
        return True
    if pkt.proto == "udp" and pkt.dst_port in (67, 68, 547):
        return True
    if pkt.proto == "icmpv6":
        return True
    return False


def audit_packets(packets: Sequence[ParsedPacket], policy: EgressPolicy) -> AuditReport:
    """Audit decoded packets against an EgressPolicy."""
    report = AuditReport(total_packets=len(packets))
    src_filter = ipaddress.ip_address(policy.source_ip) if policy.source_ip else None

    def record(pkt: ParsedPacket, category: str, detail: str) -> None:
        report.counts_by_category[category] = report.counts_by_category.get(category, 0) + 1
        report.findings.append(
            LeakFinding(
                packet_index=pkt.index,
                category=category,
                dst_ip=str(pkt.dst_ip),
                dst_port=pkt.dst_port,
                proto=pkt.proto,
                detail=detail,
            )
        )

    for pkt in packets:
        # Filter only within the same IP version so setting an IPv4 source_ip
        # can never hide an IPv6 leak on a dual-stack interface.
        if src_filter is not None and pkt.src_ip.version == src_filter.version and pkt.src_ip != src_filter:
            report.ignored_packets += 1
            continue
        if pkt.dst_ip.is_loopback:
            report.ignored_packets += 1
            continue
        if policy.ignore_link_local and _is_link_local_noise(pkt):
            report.ignored_packets += 1
            continue

        report.audited_packets += 1
        stun_method = None if pkt.is_fragment_tail else parse_stun_method(pkt.payload)
        on_turn = policy.is_turn(pkt.dst_ip, pkt.dst_port, pkt.proto)

        # Firewall check: eduroam-like TCP-443-only
        if policy.tcp_443_only and (pkt.proto != "tcp" or pkt.dst_port != 443):
            record(pkt, "non_tcp_443", f"non-TCP/443 egress in tcp443-only mode ({pkt.proto} port={pkt.dst_port})")
            continue

        # DNS / DoT / mDNS / LLMNR outside allowed DNS
        if pkt.proto in ("tcp", "udp") and pkt.dst_port in (53, 853, 5353, 5355):
            if not policy.is_dns_allowed(pkt.dst_ip, pkt.dst_port, pkt.proto):
                record(pkt, "dns_outside_path", f"DNS/DoT/mDNS lookup outside bound path (port={pkt.dst_port})")
                continue
            report.allowed_packets += 1
            continue

        # STUN / TURN packet inspection
        if stun_method is not None:
            if on_turn and stun_method in TURN_METHODS:
                report.allowed_packets += 1
                continue
            if on_turn and stun_method == STUN_METHOD_BINDING and policy.allow_stun_binding_to_turn:
                report.allowed_packets += 1
                continue
            if stun_method == STUN_METHOD_BINDING or not on_turn:
                record(
                    pkt,
                    "stun_leak",
                    f"STUN/TURN magic-cookie packet (method=0x{stun_method:04x}) disallowed here",
                )
                continue

        # Allowlisted path check
        if policy.is_allowed(pkt.dst_ip, pkt.dst_port, pkt.proto):
            report.allowed_packets += 1
            continue

        # Classify disallowed egress precisely
        if pkt.proto in ("tcp", "udp") and (pkt.dst_port in (5060, 5061) or _looks_like_sip(pkt.payload)):
            record(pkt, "direct_sip_leak", f"direct SIP outside bound path (port={pkt.dst_port})")
        elif pkt.proto == "udp" and _looks_like_rtp(pkt.payload):
            record(pkt, "direct_rtp_leak", f"direct RTP outside bound path (port={pkt.dst_port})")
        elif pkt.is_fragment_tail:
            record(pkt, "disallowed_fragment", "IP fragment tail to disallowed destination")
        else:
            record(pkt, "disallowed_endpoint", f"egress outside allowlist ({pkt.proto} port={pkt.dst_port})")

    return report


def audit_pcap(path: str | Path, policy: EgressPolicy) -> AuditReport:
    """Decode and audit a pcap or pcapng capture file."""
    packets: list[ParsedPacket] = []
    for idx, (ts, linktype, frame) in enumerate(iter_capture_packets(path)):
        pkt = decode_packet(idx, ts, linktype, frame)
        if pkt is not None:
            packets.append(pkt)
    return audit_packets(packets, policy)


def write_pcap(path: str | Path, frames: Sequence[tuple[float, bytes]], linktype: int = DLT_EN10MB) -> None:
    """Write classic little-endian pcap frames (used by tests and fixtures)."""
    out = bytearray(struct.pack("<IHHiIII", 0xA1B2C3D4, 2, 4, 0, 0, 65535, linktype))
    for ts, frame in frames:
        sec = int(ts)
        usec = int(round((ts - sec) * 1_000_000))
        out.extend(struct.pack("<IIII", sec, usec, len(frame), len(frame)))
        out.extend(frame)
    Path(path).write_bytes(bytes(out))


def redact_secrets(text: str) -> str:
    """Mask credential-like key/value pairs and auth headers in logs and diagnostics."""
    out = _AUTH_HDR_RE.sub(lambda m: f"{m.group(1)}{m.group(2)}<masked>", text)
    return _SECRET_RE.sub(lambda m: f"{m.group(1)}{m.group(2)}<masked>", out)


def parse_media_counters(text: str) -> tuple[int, int] | None:
    """Extract ``(rx_packets, tx_packets)`` from UI stats, es-pbx output, or JSON."""
    stripped = text.strip()
    if stripped.startswith("{"):
        try:
            obj = json.loads(stripped)
            if "rx_packets" in obj and "tx_packets" in obj:
                return int(obj["rx_packets"]), int(obj["tx_packets"])
        except (ValueError, TypeError):
            pass
    m = _UI_STATS_RE.search(text)
    if m:
        return int(m.group(1).replace(",", "")), int(m.group(2).replace(",", ""))
    m = _PBX_STATS_RE.search(text)
    if m:
        return int(m.group(1)), int(m.group(2))
    return None


_OFFLINE_REASON_RE = re.compile(
    r"(?i)(built-in tailscale offline|signaling proxy unavailable|relay-only media unavailable|"
    r"captive portal|auth(?:entication)? (?:failed|refused|denied)|offline|unregistered|"
    r"cannot restrict media to relay|needs sign-in|socks.{0,20}(?:failed|refused|closed|down)|"
    r"turn.{0,20}(?:refused|denied|failed))"
)
_ONLINE_RE = re.compile(r"(?i)(registration ok|sip online)")


def evaluate_fail_closed(log_text: str) -> tuple[bool, str]:
    """Check that logs/UI stayed offline with an explicit reason and never registered."""
    sanitized = redact_secrets(log_text)
    if _ONLINE_RE.search(sanitized):
        return False, "unexpected Registration Ok / SIP Online during fail-closed test"
    m = _OFFLINE_REASON_RE.search(sanitized)
    if not m:
        return False, "no explicit offline/refusal reason observed in logs or UI"
    return True, f"offline with reason: {m.group(1)}"


def _parse_rules(values: Sequence[str], default_proto: str | None = None) -> tuple[EndpointRule, ...]:
    return tuple(EndpointRule.parse(v, default_proto=default_proto) for v in values)


def main(argv: Sequence[str] | None = None) -> int:
    import argparse

    parser = argparse.ArgumentParser(description="Audit emulator egress pcap/pcapng for leaks.")
    parser.add_argument("pcap", help="Path to pcap or pcapng capture file")
    parser.add_argument("--allow-socks", action="append", default=[], help="ip[/cidr][:port][/proto]")
    parser.add_argument("--allow-turn", action="append", default=[], help="ip[/cidr][:port][/proto]")
    parser.add_argument("--allow-tailnet", action="append", default=[], help="ip[/cidr][:port][/proto]")
    parser.add_argument("--allow-dns", action="append", default=[], help="ip[/cidr][:port][/proto]")
    parser.add_argument("--allow-portal", action="append", default=[], help="ip[/cidr][:port][/proto]")
    parser.add_argument("--source-ip", default=None, help="Audit only egress packets from this IP")
    parser.add_argument("--tcp-443-only", action="store_true", help="Fail any non-TCP/443 egress")
    parser.add_argument("--allow-stun-binding-to-turn", action="store_true")
    parser.add_argument("--ignore-link-local", action="store_true")
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args(argv)

    policy = EgressPolicy(
        allowed_socks=_parse_rules(args.allow_socks),
        allowed_turn=_parse_rules(args.allow_turn),
        allowed_tailnet=_parse_rules(args.allow_tailnet),
        allowed_dns=_parse_rules(args.allow_dns),
        allowed_captive_portal=_parse_rules(args.allow_portal),
        source_ip=args.source_ip,
        tcp_443_only=args.tcp_443_only,
        allow_stun_binding_to_turn=args.allow_stun_binding_to_turn,
        ignore_link_local=args.ignore_link_local,
    )
    report = audit_pcap(args.pcap, policy)
    if args.json:
        print(json.dumps(report.to_dict(), indent=2))
    else:
        status = "CLEAN" if report.clean else "LEAK"
        print(
            f"{status}: total={report.total_packets} audited={report.audited_packets} "
            f"allowed={report.allowed_packets} ignored={report.ignored_packets} leaks={len(report.findings)}"
        )
        for cat, count in sorted(report.counts_by_category.items()):
            print(f"  {cat}: {count}")
        for finding in report.findings[:20]:
            print(
                f"  pkt#{finding.packet_index} [{finding.category}] "
                f"{finding.proto} -> {finding.dst_ip}:{finding.dst_port}: {finding.detail}"
            )
    return 0 if report.clean else 1


if __name__ == "__main__":
    raise SystemExit(main())
