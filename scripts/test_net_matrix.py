"""Unit tests for scripts/net_matrix matrix spec and pcap/pcapng leak auditor (issue #481)."""

from __future__ import annotations

import ipaddress
import json
from pathlib import Path
import struct
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from scripts.net_matrix.matrix import (
    BINDINGS,
    ENGINES,
    build_matrix,
    cell_command,
    get_cell,
    render_results_table,
)
from scripts.net_matrix.pcap_audit import (
    DLT_EN10MB,
    DLT_LINUX_SLL,
    DLT_LINUX_SLL2,
    DLT_RAW,
    EgressPolicy,
    EndpointRule,
    STUN_MAGIC_COOKIE,
    audit_pcap,
    evaluate_fail_closed,
    parse_media_counters,
    redact_secrets,
    write_pcap,
)


def _ipv4_packet(src: str, dst: str, proto: int, l4: bytes, frag_flags: int = 0) -> bytes:
    total = 20 + len(l4)
    hdr = struct.pack(
        "!BBHHHBBH4s4s",
        0x45,
        0,
        total,
        0,
        frag_flags,
        64,
        proto,
        0,
        ipaddress.IPv4Address(src).packed,
        ipaddress.IPv4Address(dst).packed,
    )
    return hdr + l4


def _ipv6_packet(src: str, dst: str, next_hdr: int, l4: bytes) -> bytes:
    hdr = struct.pack(
        "!IHBB16s16s",
        0x60000000,
        len(l4),
        next_hdr,
        64,
        ipaddress.IPv6Address(src).packed,
        ipaddress.IPv6Address(dst).packed,
    )
    return hdr + l4


def _udp(src_port: int, dst_port: int, payload: bytes) -> bytes:
    return struct.pack("!HHHH", src_port, dst_port, 8 + len(payload), 0) + payload


def _tcp(src_port: int, dst_port: int, payload: bytes = b"") -> bytes:
    return struct.pack("!HHIIBBHHH", src_port, dst_port, 1, 0, 0x50, 0x18, 65535, 0, 0) + payload


def _eth(ip_pkt: bytes, ethertype: int = 0x0800) -> bytes:
    return b"\xaa\xbb\xcc\xdd\xee\xff\x00\x11\x22\x33\x44\x55" + struct.pack("!H", ethertype) + ip_pkt


def _sll2(ip_pkt: bytes, ethertype: int = 0x0800) -> bytes:
    return struct.pack("!HHIHBBBB", ethertype, 0, 1, 1, 0, 6, 0, 0) + (b"\x00" * 6) + ip_pkt


def _sll1(ip_pkt: bytes, ethertype: int = 0x0800) -> bytes:
    return struct.pack("!HHH8sH", 4, 1, 6, b"\x00" * 8, ethertype) + ip_pkt


def _stun_msg(msg_type: int, extra_attrs: bytes = b"") -> bytes:
    tx_id = b"\x01\x02\x03\x04\x05\x06\x07\x08\x09\x0a\x0b\x0c"
    return struct.pack("!HH", msg_type, len(extra_attrs)) + STUN_MAGIC_COOKIE + tx_id + extra_attrs


def _write_pcapng_eth(path: Path, frames: list[bytes]) -> None:
    def block(btype: int, body: bytes) -> bytes:
        pad = (-len(body)) % 4
        body_p = body + (b"\x00" * pad)
        total = 12 + len(body_p)
        return struct.pack("<II", btype, total) + body_p + struct.pack("<I", total)

    shb = block(0x0A0D0D0A, struct.pack("<IHHIq", 0x1A2B3C4D, 1, 0, 0, -1))
    idb = block(0x00000001, struct.pack("<HHI", DLT_EN10MB, 0, 65535))
    epbs = b"".join(
        block(0x00000006, struct.pack("<IIIII", 0, 0, idx, len(f), len(f)) + f)
        for idx, f in enumerate(frames, start=1)
    )
    path.write_bytes(shb + idb + epbs)


class MatrixDefinitionTest(unittest.TestCase):
    def test_engine_symmetry_and_unique_ids(self) -> None:
        cells = build_matrix()
        ids = [c.cell_id for c in cells]
        self.assertEqual(len(ids), len(set(ids)))

        linphone = [(c.binding, c.scenario, c.firewall, c.fault, c.expect) for c in cells if c.engine == "linphone"]
        baresip = [(c.binding, c.scenario, c.firewall, c.fault, c.expect) for c in cells if c.engine == "baresip"]
        self.assertEqual(linphone, baresip)
        self.assertEqual(ENGINES, ("linphone", "baresip"))
        self.assertEqual(BINDINGS, ("tailnet-only", "socks-turn-only", "both"))

    def test_covers_required_scenarios_and_single_command(self) -> None:
        cells = build_matrix()
        scenarios = {c.scenario for c in cells}
        for required in (
            "baseline-call",
            "tcp443-only",
            "wifi-lte-handoff",
            "wrong-socks-creds",
            "socks-down-mid-call",
            "turn-refused",
            "captive-portal",
            "loopback-peer-refused",
            "simultaneous-dual-path",
        ):
            self.assertIn(required, scenarios)
        for cell in cells:
            self.assertEqual(get_cell(cell.cell_id), cell)
            cmd = cell_command(cell, mode="synthetic", seat="138")
            self.assertIn(cell.cell_id, cmd)
            self.assertNotIn("\n", cmd)

    def test_render_results_table(self) -> None:
        md = render_results_table([
            {
                "cell_id": "linphone__socks-turn-only__baseline-call",
                "engine": "linphone",
                "binding": "socks-turn-only",
                "scenario": "baseline-call",
                "status": "BLOCKED",
                "rx_packets": 0,
                "tx_packets": 0,
                "leak_count": 0,
                "reason": "pending #472 | AGY-1 TURN",
            }
        ])
        self.assertIn("| **BLOCKED** | 0/0 | 0 |", md)
        self.assertIn("pending #472 \\| AGY-1 TURN", md)


class PcapAuditTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)
        self.emu_ip = "10.99.0.2"
        self.socks_ip = "198.51.100.10"
        self.turn_ip = "198.51.100.20"
        self.policy = EgressPolicy(
            allowed_socks=(EndpointRule.parse(f"{self.socks_ip}:443/tcp"),),
            allowed_turn=(EndpointRule.parse(f"{self.turn_ip}:443/tcp"), EndpointRule.parse(f"{self.turn_ip}:3478/udp")),
            allowed_tailnet=(EndpointRule.parse("100.64.0.0/10"),),
            source_ip=self.emu_ip,
            ignore_link_local=True,
        )

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def _audit_frames(self, frames: list[bytes], linktype: int = DLT_EN10MB, policy: EgressPolicy | None = None):
        p = self.dir / "test.pcap"
        write_pcap(p, [(float(i), f) for i, f in enumerate(frames)], linktype=linktype)
        return audit_pcap(p, policy or self.policy)

    def test_clean_socks_turn_and_tailnet_capture_passes(self) -> None:
        turn_alloc = _stun_msg(0x0003)  # Allocate Request
        turn_refresh = _stun_msg(0x0004)  # Refresh Request
        frames = [
            _eth(_ipv4_packet(self.emu_ip, self.socks_ip, 6, _tcp(51000, 443, b"\x16\x03\x01\x00\x05"))),
            _eth(_ipv4_packet(self.emu_ip, self.turn_ip, 6, _tcp(51001, 443, b"\x17\x03\x03\x00\x05"))),
            _eth(_ipv4_packet(self.emu_ip, self.turn_ip, 17, _udp(52000, 3478, turn_alloc))),
            _eth(_ipv4_packet(self.emu_ip, self.turn_ip, 17, _udp(52000, 3478, turn_refresh))),
            _eth(_ipv4_packet(self.emu_ip, "100.85.33.8", 17, _udp(41641, 41641, b"wg"))),
            # Inbound reply packet from non-source IP must be ignored when source_ip is set
            _eth(_ipv4_packet(self.socks_ip, self.emu_ip, 6, _tcp(443, 51000, b"reply"))),
            # Link-local multicast ignored when ignore_link_local=True
            _eth(_ipv4_packet(self.emu_ip, "224.0.0.251", 17, _udp(5353, 5353, b"mdns"))),
        ]
        report = self._audit_frames(frames)
        self.assertTrue(report.clean, report.to_dict())
        self.assertEqual(report.allowed_packets, 5)
        self.assertEqual(report.ignored_packets, 2)

    def test_catches_dns_dot_stun_direct_sip_and_rtp_leaks(self) -> None:
        # Positive-control leak pcaps (issue #481): each class must be detected.
        stun_binding = _stun_msg(0x0001)  # STUN Binding Request
        rtp_pkt = bytes([0x80, 0x00, 0x00, 0x01, 0, 0, 0, 160, 0x12, 0x34, 0x56, 0x78]) + b"\x00" * 160
        frames = [
            _eth(_ipv4_packet(self.emu_ip, "8.8.8.8", 17, _udp(54000, 53, b"\x12\x34dns"))),
            _eth(_ipv4_packet(self.emu_ip, "1.1.1.1", 6, _tcp(54001, 853, b"dot"))),
            _eth(_ipv4_packet(self.emu_ip, "192.0.2.55", 17, _udp(54002, 3478, stun_binding))),
            _eth(_ipv4_packet(self.emu_ip, self.turn_ip, 17, _udp(54003, 3478, stun_binding))),
            _eth(_ipv4_packet(self.emu_ip, "192.0.2.77", 6, _tcp(54004, 5061, b"REGISTER sip:x SIP/2.0\r\n"))),
            _eth(_ipv4_packet(self.emu_ip, "192.0.2.77", 6, _tcp(54005, 8443, b"INVITE sip:y SIP/2.0\r\n"))),
            _eth(_ipv4_packet(self.emu_ip, "192.0.2.88", 17, _udp(40000, 40002, rtp_pkt))),
        ]
        report = self._audit_frames(frames)
        self.assertFalse(report.clean)
        self.assertEqual(report.counts_by_category["dns_outside_path"], 2)
        self.assertEqual(report.counts_by_category["stun_leak"], 2)
        self.assertEqual(report.counts_by_category["direct_sip_leak"], 2)
        self.assertEqual(report.counts_by_category["direct_rtp_leak"], 1)

    def test_catches_disallowed_endpoint_positive_control(self) -> None:
        # Positive-control: arbitrary non-allowlisted egress (not DNS/STUN/SIP/RTP) is a leak.
        frames = [
            _eth(_ipv4_packet(self.emu_ip, "203.0.113.9", 6, _tcp(54010, 80, b"GET / HTTP/1.0\r\n"))),
            _eth(_ipv4_packet(self.emu_ip, "203.0.113.9", 17, _udp(54011, 9999, b"junk"))),
        ]
        report = self._audit_frames(frames)
        self.assertFalse(report.clean)
        self.assertEqual(report.counts_by_category["disallowed_endpoint"], 2)

    def test_tcp443_only_rejects_udp_and_other_ports(self) -> None:
        policy = EgressPolicy(
            allowed_socks=(EndpointRule.parse(f"{self.socks_ip}:443/tcp"),),
            allowed_turn=(EndpointRule.parse(f"{self.turn_ip}:443/tcp"), EndpointRule.parse(f"{self.turn_ip}:3478/udp")),
            source_ip=self.emu_ip,
            tcp_443_only=True,
        )
        frames = [
            _eth(_ipv4_packet(self.emu_ip, self.socks_ip, 6, _tcp(50000, 443, b"ok"))),
            _eth(_ipv4_packet(self.emu_ip, self.turn_ip, 17, _udp(50001, 3478, _stun_msg(0x0003)))),
            _eth(_ipv4_packet(self.emu_ip, self.socks_ip, 6, _tcp(50002, 5061, b"nope"))),
        ]
        report = self._audit_frames(frames, policy=policy)
        self.assertFalse(report.clean)
        self.assertEqual(report.allowed_packets, 1)
        self.assertEqual(report.counts_by_category["non_tcp_443"], 2)

    def test_supports_sll_sll2_raw_ipv6_fragments_and_pcapng(self) -> None:
        ipv6_leak = _ipv6_packet("2001:db8::1", "2606:4700:4700::1111", 17, _udp(50000, 53, b"dns"))
        frag_tail = _ipv4_packet(self.emu_ip, "192.0.2.99", 17, b"\x00" * 16, frag_flags=0x0008)

        # Even with IPv4 source_ip set, opposite-family IPv6 DNS leaks must still be caught.
        self.assertEqual(
            self._audit_frames([_sll1(ipv6_leak, ethertype=0x86DD)], linktype=DLT_LINUX_SLL).counts_by_category["dns_outside_path"],
            1,
        )
        self.assertEqual(
            self._audit_frames([_sll2(ipv6_leak, ethertype=0x86DD)], linktype=DLT_LINUX_SLL2).counts_by_category["dns_outside_path"],
            1,
        )
        self.assertEqual(
            self._audit_frames([frag_tail], linktype=DLT_RAW).counts_by_category["disallowed_fragment"],
            1,
        )
        ng_path = self.dir / "test.pcapng"
        _write_pcapng_eth(ng_path, [_eth(ipv6_leak, ethertype=0x86DD)])
        report = audit_pcap(ng_path, EgressPolicy())
        self.assertEqual(report.counts_by_category["dns_outside_path"], 1)


class VerdictHelpersTest(unittest.TestCase):
    def test_redact_secrets(self) -> None:
        raw = "password=supersecret token: abc123 Proxy-Authorization: Basic dXNlcjpwYXNz ok=1"
        masked = redact_secrets(raw)
        self.assertNotIn("supersecret", masked)
        self.assertNotIn("abc123", masked)
        self.assertNotIn("dXNlcjpwYXNz", masked)
        self.assertIn("ok=1", masked)
        digest = 'Authorization: Digest username="u", response="deadbeef"\r\n'
        self.assertNotIn("deadbeef", redact_secrets(digest))
        self.assertNotIn("tok999", redact_secrets("Authorization: Bearer tok999\r\n"))

    def test_parse_media_counters(self) -> None:
        self.assertEqual(parse_media_counters("RX 84.0 kbps • Packets 1,079 • TX 84.0 kbps • Packets 912"), (1079, 912))
        self.assertEqual(parse_media_counters("PJSIP/6136-0001 Up rx 412/0 lost tx 410/0"), (412, 410))
        self.assertEqual(parse_media_counters(json.dumps({"rx_packets": 55, "tx_packets": 60})), (55, 60))
        self.assertIsNone(parse_media_counters("no stats yet"))

    def test_evaluate_fail_closed(self) -> None:
        ok, reason = evaluate_fail_closed("AccountStatus: UNREGISTERED Signaling proxy unavailable")
        self.assertTrue(ok, reason)
        ok, _ = evaluate_fail_closed("Registration Ok\nSignaling proxy unavailable")
        self.assertFalse(ok)
        ok, _ = evaluate_fail_closed("Idle screen")
        self.assertFalse(ok)


if __name__ == "__main__":
    unittest.main()
