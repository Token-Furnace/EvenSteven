"""End-to-end loopback tests for synthetic peers, emu_net commands, and runner verdicts (#481)."""

from __future__ import annotations

import base64
import json
from pathlib import Path
import re
import secrets
import socket
import ssl
import struct
import sys
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from scripts.net_matrix import emu_net
from scripts.net_matrix.matrix import get_cell
from scripts.net_matrix.pcap_audit import EgressPolicy, EndpointRule
from scripts.net_matrix.runner import (
    apk_has_native_lib,
    evaluate_cell_evidence,
    load_secrets_file,
)
from scripts.net_matrix.synthetic_peers import (
    ATTR_CHANNEL_NUMBER,
    ATTR_DATA,
    ATTR_LIFETIME,
    ATTR_REQUESTED_TRANSPORT,
    ATTR_USERNAME,
    ATTR_XOR_PEER_ADDRESS,
    CaptivePortalServer,
    Socks5Server,
    SrtpStream,
    SyntheticSipEchoServer,
    TurnServer,
    _decode_xor_addr,
    _parse_stun_attrs,
    _recv_exact,
    _stun_build,
    _xor_addr,
    generate_synthetic_ca,
)
import hashlib


def _socks_connect(host: str, port: int, user: str, pw: str, target_host: str, target_port: int, ssl_ctx=None):
    raw = socket.create_connection((host, port), timeout=5)
    sock = ssl_ctx.wrap_socket(raw, server_hostname=host) if ssl_ctx else raw
    sock.settimeout(5)
    sock.sendall(b"\x05\x01\x02")
    ver, method = _recv_exact(sock, 2)
    assert ver == 5 and method == 2, (ver, method)
    ub, pb = user.encode(), pw.encode()
    sock.sendall(bytes([1, len(ub)]) + ub + bytes([len(pb)]) + pb)
    aver, status = _recv_exact(sock, 2)
    if status != 0:
        sock.close()
        return None, "auth_failed"
    tb = target_host.encode()
    sock.sendall(bytes([5, 1, 0, 3, len(tb)]) + tb + struct.pack("!H", target_port))
    rep = _recv_exact(sock, 10)
    if rep[1] != 0:
        sock.close()
        return None, f"connect_failed:{rep[1]}"
    return sock, "ok"


class SyntheticPeersLoopbackTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls._tmp_cls = tempfile.TemporaryDirectory()
        cls.dir = Path(cls._tmp_cls.name)
        cls.pw = secrets.token_hex(8)
        cls.certs = generate_synthetic_ca(cls.dir / "certs", san_hosts=["127.0.0.1", "localhost"])
        cls.srv_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        cls.srv_ctx.load_cert_chain(str(cls.certs["server_cert"]), str(cls.certs["server_key"]))
        cls.cli_ctx = ssl.create_default_context(cafile=str(cls.certs["ca_cert"]))

    @classmethod
    def tearDownClass(cls) -> None:
        cls._tmp_cls.cleanup()

    def test_socks5_tls_carries_sip_register_invite_reinvite_and_rtp_echo(self) -> None:
        sip = SyntheticSipEchoServer("127.0.0.1", 0, tls_context=self.srv_ctx).start()
        socks = Socks5Server("127.0.0.1", 0, username="u1", password=self.pw).start()
        try:
            # Matches #472 EnsureSocksRelay: SOCKS5 USERPASS CONNECT -> verified TLS to SIP registrar.
            tun, status = _socks_connect("127.0.0.1", socks.port, "u1", self.pw, "127.0.0.1", sip.port)
            self.assertEqual(status, "ok")
            assert tun is not None
            sip_sock = self.cli_ctx.wrap_socket(tun, server_hostname="127.0.0.1")
            for msg in (
                "REGISTER sip:127.0.0.1 SIP/2.0\r\nVia: SIP/2.0/TLS 127.0.0.1\r\nFrom: <sip:a@127.0.0.1>;tag=1\r\nTo: <sip:a@127.0.0.1>\r\nCall-ID: r1\r\nCSeq: 1 REGISTER\r\nContent-Length: 0\r\n\r\n",
                "INVITE sip:600@127.0.0.1 SIP/2.0\r\nVia: SIP/2.0/TLS 127.0.0.1\r\nFrom: <sip:a@127.0.0.1>;tag=1\r\nTo: <sip:600@127.0.0.1>\r\nCall-ID: c1\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n",
                "INVITE sip:600@127.0.0.1 SIP/2.0\r\nVia: SIP/2.0/TLS 127.0.0.1\r\nFrom: <sip:a@127.0.0.1>;tag=1\r\nTo: <sip:600@127.0.0.1>;tag=es-echo\r\nCall-ID: c1\r\nCSeq: 2 INVITE\r\nContent-Length: 0\r\n\r\n",
            ):
                sip_sock.sendall(msg.encode())
                data = sip_sock.recv(4096)
                self.assertIn(b"200 OK", data)
            # Send UDP RTP directly to echo port and confirm echo back
            udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            udp.settimeout(2)
            udp.sendto(b"\x80\x00\x00\x01\x00\x00\x00\xa0\x01\x02\x03\x04hello", ("127.0.0.1", sip.rtp_port))
            echoed, _ = udp.recvfrom(4096)
            udp.close()
            self.assertTrue(echoed.endswith(b"hello"))
            sip_sock.close()
            self.assertEqual(sip.stats["registers"], 1)
            self.assertEqual(sip.stats["invites"], 1)
            self.assertEqual(sip.stats["reinvites"], 1)
            self.assertGreater(sip.stats["rtp_rx_packets"], 0)
            self.assertGreater(sip.stats["rtp_tx_packets"], 0)
            # Secret must never appear in socks event log.
            self.assertNotIn(self.pw, json.dumps(socks.events))
        finally:
            socks.stop()
            sip.stop()

    def test_srtp_stream_matches_rfc3711_key_derivation_vectors(self) -> None:
        # RFC 3711 appendix B.3
        st = SrtpStream(bytes.fromhex("E1F97A0D3E018BE0D64FA32C06DE41390EC675AD498AFEEBB6960B3AABE6"), 10)
        self.assertEqual(st._enc.hex().upper(), "C61E7A93744F39EE10734AFE3FF7A087")
        self.assertEqual(st._salt.hex().upper(), "30CBBC08863D8C85D49DB34A9AE1")
        self.assertEqual(st._auth.hex().upper(), "CEBE321F6FF7716B6FD4AB49AF256A156D38BAA4")

    def test_srtp_offer_gets_contact_and_protected_two_way_echo(self) -> None:
        sip = SyntheticSipEchoServer("127.0.0.1", 0).start()
        key = secrets.token_bytes(30)
        offer = (
            "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\n"
            "m=audio 4000 RTP/SAVP 96 0\r\na=rtpmap:96 opus/48000/2\r\n"
            "a=crypto:1 AEAD_AES_256_GCM inline:AAAA\r\n"
            f"a=crypto:2 AES_CM_128_HMAC_SHA1_80 inline:{base64.b64encode(key).decode()}\r\n"
            "m=video 4002 RTP/SAVP 97\r\n"
        )

        def invite(cid: str, sdp: str) -> str:
            s.sendall((
                "INVITE sip:600@127.0.0.1 SIP/2.0\r\nVia: SIP/2.0/TCP 127.0.0.1\r\nFrom: <sip:a@127.0.0.1>;tag=1\r\n"
                f"To: <sip:600@127.0.0.1>\r\nCall-ID: {cid}\r\nCSeq: 1 INVITE\r\nContent-Length: {len(sdp)}\r\n\r\n{sdp}"
            ).encode())
            return s.recv(8192).decode()

        try:
            with socket.create_connection(("127.0.0.1", sip.port), 2) as s, \
                    socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
                s.settimeout(2)
                udp.settimeout(2)
                ans = invite("s1", offer)
                self.assertIn(f"\r\nContact: <sip:echo@127.0.0.1:{sip.port};transport=tcp>\r\n", ans)
                self.assertIn(f"m=audio {sip.rtp_port} RTP/SAVP 0\r\n", ans)
                self.assertIn("m=video 0 RTP/SAVP 97\r\n", ans)
                got = re.search(r"a=crypto:2 AES_CM_128_HMAC_SHA1_80 inline:(\S+)", ans)
                assert got is not None
                answer_key = base64.b64decode(got.group(1))
                self.assertNotEqual(answer_key, key)
                up, down = SrtpStream(key, 10), SrtpStream(answer_key, 10)
                for seq in (65534, 65535, 0, 1):  # across the sequence number wrap (RFC 3711 section 3.3.1)
                    udp.sendto(up.protect(struct.pack("!BBHII", 0x80, 0, seq, 160, 7) + b"voice"), ("127.0.0.1", sip.rtp_port))
                    raw = udp.recv(2048)
                    self.assertNotIn(b"voice", raw)
                    plain = down.unprotect(raw)
                    assert plain is not None
                    self.assertTrue(plain.endswith(b"voice"))
                    self.assertNotEqual(plain[8:12], struct.pack("!I", 7))
                # Unprotected media must not be echoed while SRTP is negotiated.
                udp.settimeout(0.3)
                udp.sendto(struct.pack("!BBHII", 0x80, 0, 5, 160, 7) + b"clear-audio", ("127.0.0.1", sip.rtp_port))
                with self.assertRaises(socket.timeout):
                    udp.recv(2048)
                self.assertEqual(sip.stats["srtp_auth_fail"], 1)
                self.assertEqual(sip.stats["rtp_rx_packets"], 4)
                bad = offer.replace("AES_CM_128_HMAC_SHA1_80", "UNKNOWN_SUITE")
                self.assertTrue(invite("s2", bad).startswith("SIP/2.0 488 "))
        finally:
            sip.stop()

    def test_echo_answers_odd_offers_and_counts_only_call_media(self) -> None:
        sip = SyntheticSipEchoServer("127.0.0.1", 0).start()
        key = secrets.token_bytes(30)

        def sdp(proto: str = "RTP/AVP", extra: str = "", media: str = "audio") -> str:
            return f"v=0\r\ns=-\r\nt=0 0\r\nm={media} 4000 {proto} 0\r\n{extra}"

        def crypto(k: bytes) -> str:
            return f"a=crypto:1 AES_CM_128_HMAC_SHA1_80 inline:{base64.b64encode(k).decode()}\r\n"

        def rtp(seq: int, payload: bytes = b"\x80voice") -> bytes:
            return struct.pack("!BBHII", 0x80, 0, seq, 160, 7) + payload

        with socket.create_connection(("127.0.0.1", sip.port), 2) as s, \
                socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
            s.settimeout(2)

            def send(method: str, body: str = "") -> str:
                s.sendall((
                    f"{method} sip:600@127.0.0.1 SIP/2.0\r\nVia: SIP/2.0/TCP 127.0.0.1\r\nFrom: <sip:a@127.0.0.1>;tag=1\r\n"
                    f"To: <sip:600@127.0.0.1>\r\nCall-ID: h1\r\nCSeq: 1 {method}\r\nContent-Length: {len(body)}\r\n\r\n{body}"
                ).encode())
                return s.recv(8192).decode()

            def echo(pkt: bytes) -> bytes | None:
                udp.settimeout(0.3)
                udp.sendto(pkt, ("127.0.0.1", sip.rtp_port))
                try:
                    return udp.recv(2048)
                except socket.timeout:
                    return None

            try:
                # Keys that cannot be used: 488, and the connection goes on.
                for bad in ("a=crypto:1 AES_CM_128_HMAC_SHA1_80 inline:AAA\r\n", crypto(key[:29]), crypto(key + b"x")):
                    self.assertTrue(send("INVITE", sdp("RTP/SAVP", bad)).startswith("SIP/2.0 488 "))
                self.assertIn("a=crypto:1 ", send("INVITE", sdp("RTP/SAVP", crypto(key[:29]) + crypto(key))))
                up = SrtpStream(key, 10)
                self.assertIsNotNone(echo(up.protect(rtp(1))))
                self.assertGreater(sip.stats["rtp_rx_peak"], 0)
                # A refused re-INVITE leaves the call as it was.
                for refused in (sdp("RTP/SAVP"), "v=0\r\ns=-\r\nt=0 0\r\n"):
                    self.assertTrue(send("INVITE", refused).startswith("SIP/2.0 488 "))
                self.assertIsNotNone(echo(up.protect(rtp(2))))
                # Hold: the answer mirrors the direction and nothing comes back.
                for offered, answered in (("sendonly", "recvonly"), ("inactive", "inactive"), ("recvonly", "sendonly")):
                    self.assertIn(f"a={answered}\r\n", send("INVITE", sdp("RTP/SAVP", crypto(key) + f"a={offered}\r\n")))
                    self.assertIsNone(echo(up.protect(rtp(3))))
                self.assertEqual(sip.stats["srtp_calls"], 1)
                # A re-INVITE without crypto makes the call plain.
                self.assertNotIn("a=crypto", send("INVITE", sdp()))
                self.assertEqual(echo(rtp(4)), rtp(4))
                self.assertEqual(sip.stats["srtp_auth_fail"], 0)
                seen = sip.stats["rtp_rx_packets"]
                self.assertIsNone(echo(b"NOT-RTP-GARBAGE!!"))
                # Video only: refused, no audio line is made up.
                ans = send("INVITE", sdp(media="video"))
                self.assertIn("m=video 0 RTP/AVP 0\r\n", ans)
                self.assertNotIn("m=audio", ans)
                send("INVITE", sdp())
                send("BYE")
                self.assertIsNone(echo(rtp(5)))
                self.assertEqual(sip.stats["rtp_rx_packets"], seen)
                self.assertEqual(sip.stats["rtp_invalid"], 2)
            finally:
                sip.stop()

    def test_tls_wrapped_socks5_proxy_carries_sip_register(self) -> None:
        sip = SyntheticSipEchoServer("127.0.0.1", 0).start()
        socks = Socks5Server("127.0.0.1", 0, username="u1", password=self.pw, tls_context=self.srv_ctx).start()
        try:
            tun, status = _socks_connect("127.0.0.1", socks.port, "u1", self.pw, "127.0.0.1", sip.port, self.cli_ctx)
            self.assertEqual(status, "ok")
            assert tun is not None
            tun.sendall(
                b"REGISTER sip:127.0.0.1 SIP/2.0\r\nVia: SIP/2.0/TCP 127.0.0.1\r\n"
                b"From: <sip:a@127.0.0.1>;tag=1\r\nTo: <sip:a@127.0.0.1>\r\n"
                b"Call-ID: r2\r\nCSeq: 1 REGISTER\r\nContent-Length: 0\r\n\r\n"
            )
            self.assertIn(b"200 OK", tun.recv(4096))
            tun.close()
        finally:
            socks.stop()
            sip.stop()

    def test_socks5_wrong_creds_and_midcall_kill(self) -> None:
        sip = SyntheticSipEchoServer("127.0.0.1", 0).start()
        socks = Socks5Server("127.0.0.1", 0, username="u1", password=self.pw).start()
        try:
            sock, status = _socks_connect("127.0.0.1", socks.port, "u1", "wrong-pass", "127.0.0.1", sip.port)
            self.assertIsNone(sock)
            self.assertEqual(status, "auth_failed")
            self.assertEqual(sip.stats["registers"], 0)

            tun, status = _socks_connect("127.0.0.1", socks.port, "u1", self.pw, "127.0.0.1", sip.port)
            self.assertEqual(status, "ok")
            assert tun is not None
            killed = socks.kill_active()
            self.assertGreaterEqual(killed, 1)
            self.assertEqual(tun.recv(16), b"")
            tun.close()
        finally:
            socks.stop()
            sip.stop()

    def test_turn_tcp_tls_allocate_channel_relay_and_refuse_fault(self) -> None:
        echo = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        echo.bind(("127.0.0.1", 0))
        echo_port = echo.getsockname()[1]
        echo.settimeout(3)

        turn = TurnServer("127.0.0.1", 0, transport="tcp", tls_context=self.srv_ctx, username="tu", password=self.pw).start()
        bad_turn = TurnServer("127.0.0.1", 0, transport="tcp", refuse_allocate=True).start()
        try:
            key = hashlib.md5(f"tu:evensteven.test:{self.pw}".encode()).digest()
            raw = socket.create_connection(("127.0.0.1", turn.port), timeout=5)
            s = self.cli_ctx.wrap_socket(raw, server_hostname="127.0.0.1")
            alloc_req = _stun_build(
                0x0003, b"123456789012",
                [(ATTR_REQUESTED_TRANSPORT, b"\x11\x00\x00\x00"), (ATTR_USERNAME, b"tu")],
                integrity_key=key,
            )
            s.sendall(alloc_req)
            hdr = _recv_exact(s, 4)
            mtype, mlen = struct.unpack("!HH", hdr)
            body = _recv_exact(s, 16 + mlen)
            self.assertEqual(mtype, 0x0103)
            _, _, attrs, _ = _parse_stun_attrs(hdr + body)
            self.assertIn(ATTR_LIFETIME, attrs)

            # ChannelBind + ChannelData relay to UDP echo socket
            cb = _stun_build(
                0x0009, b"abcdefghijkl",
                [(ATTR_CHANNEL_NUMBER, struct.pack("!HH", 0x4000, 0)), (ATTR_XOR_PEER_ADDRESS, _xor_addr("127.0.0.1", echo_port)), (ATTR_USERNAME, b"tu")],
                integrity_key=key,
            )
            s.sendall(cb)
            ch_hdr = _recv_exact(s, 4)
            ch_type, ch_len = struct.unpack("!HH", ch_hdr)
            _recv_exact(s, 16 + ch_len)
            self.assertEqual(ch_type, 0x0109)

            payload = b"rtp-via-turn"
            s.sendall(struct.pack("!HH", 0x4000, len(payload)) + payload)
            got, relay_peer = echo.recvfrom(4096)
            self.assertEqual(got, payload)
            echo.sendto(b"return-rtp", relay_peer)
            r_hdr = _recv_exact(s, 4)
            r_ch, r_len = struct.unpack("!HH", r_hdr)
            r_data = _recv_exact(s, r_len + ((-r_len) % 4))[:r_len]
            self.assertEqual(r_ch, 0x4000)
            self.assertEqual(r_data, b"return-rtp")
            s.close()

            # Refuse allocate fault
            bs = socket.create_connection(("127.0.0.1", bad_turn.port), timeout=5)
            bs.sendall(_stun_build(0x0003, b"999999999999", [(ATTR_REQUESTED_TRANSPORT, b"\x11\x00\x00\x00")]))
            bhdr = _recv_exact(bs, 4)
            bmtype, bmlen = struct.unpack("!HH", bhdr)
            _recv_exact(bs, 16 + bmlen)
            self.assertEqual(bmtype, 0x0113)
            self.assertEqual(bad_turn.stats["refused_allocations"], 1)
            bs.close()
        finally:
            echo.close()
            turn.stop()
            bad_turn.stop()

    def test_captive_portal_redirects_generate_204(self) -> None:
        portal = CaptivePortalServer("127.0.0.1", 0).start()
        try:
            s = socket.create_connection(("127.0.0.1", portal.port), timeout=5)
            s.sendall(b"GET /generate_204 HTTP/1.1\r\nHost: connectivitycheck.gstatic.com\r\n\r\n")
            resp = s.recv(4096)
            s.close()
            self.assertIn(b"302 Found", resp)
            self.assertIn(b"/portal", resp)
        finally:
            portal.stop()


class EmuNetAndRunnerTest(unittest.TestCase):
    def test_netns_commands_isolate_seat_and_clean_up_input_and_forward(self) -> None:
        cfg = emu_net.NetnsConfig(seat="138")
        create = emu_net.build_create_commands(cfg)
        teardown = emu_net.build_teardown_commands(cfg)
        self.assertTrue(any("FORWARD" in c and "ESFW_138" in c for c in create))
        self.assertTrue(any("INPUT" in c and "ESFW_138" in c for c in create))
        self.assertTrue(any("FORWARD" in c and "ESFW_138" in c for c in teardown))
        self.assertTrue(any("INPUT" in c and "ESFW_138" in c for c in teardown))
        fw443 = emu_net.build_firewall_commands(cfg, "tcp443-only")
        self.assertTrue(any("443" in c and "ACCEPT" in c for c in fw443))
        self.assertTrue(any("DROP" in c for c in fw443))

    def test_probe_loopback_refusal_wraps_timeout_and_detects_sip_200(self) -> None:
        from unittest import mock

        seen_cmds: list[list[str]] = []

        def fake_run(cmd, **_kw):
            seen_cmds.append(list(cmd))
            return mock.Mock(stdout="SIP/2.0 200 OK\r\n\r\nRC=0\n", stderr="")

        with mock.patch("scripts.net_matrix.emu_net.subprocess.run", side_effect=fake_run):
            refused, detail = emu_net.probe_loopback_refusal("adb", "emulator-5570", 37687)
        self.assertFalse(refused)
        self.assertIn("NOT refused", detail)
        self.assertIn("timeout 6", seen_cmds[0][-1])
        self.assertIn("CSeq: 1 OPTIONS", seen_cmds[0][-1])

    def test_runner_blocks_stub_refusal_instead_of_false_pass_on_negative_cell(self) -> None:
        cell = get_cell("linphone__socks-turn-only__wrong-socks-creds")
        status, _, _, _, reason = evaluate_cell_evidence(
            cell,
            log_text="AccountStatus: UNREGISTERED Signaling proxy unavailable",
            fault_exercised=False,
        )
        self.assertEqual(status, "BLOCKED", reason)

        status_refused, _, _, _, reason_refused = evaluate_cell_evidence(
            cell,
            log_text="LinphoneEngine: account signaling proxy refused: fields=signalingProxyType",
            fault_exercised=False,
        )
        self.assertEqual(status_refused, "BLOCKED", reason_refused)

        turn_cell = get_cell("linphone__socks-turn-only__turn-refused")
        status_media_refused, _, _, _, reason_media_refused = evaluate_cell_evidence(
            turn_cell,
            log_text="LinphoneEngine: account media relay refused: fields=mediaRelayPolicy",
            fault_exercised=False,
        )
        self.assertEqual(status_media_refused, "BLOCKED", reason_media_refused)

        status_real, _, _, _, _ = evaluate_cell_evidence(
            cell,
            log_text="SOCKS auth failed: account offline",
            fault_exercised=True,
        )
        self.assertEqual(status_real, "PASS")

    def test_loopback_peer_refused_requires_foreign_refused_and_same_uid_allowed(self) -> None:
        # #491: foreign UID/socket must be refused; same-UID app control must still be allowed.
        cell = get_cell("linphone__socks-turn-only__loopback-peer-refused")
        status, _, _, _, reason = evaluate_cell_evidence(
            cell,
            log_text="Registration Ok\nrelay_port=46031",
            peer_probe_result=(True, "foreign loopback probe closed/refused (RC=1)"),
            peer_probe_same_uid_result=(True, "same-UID probe connected and read SIP OPTIONS"),
        )
        self.assertEqual(status, "PASS", reason)
        self.assertIn("same-UID control allowed", reason)

        blocked, _, _, _, reason = evaluate_cell_evidence(
            cell,
            log_text="Registration Ok\nrelay_port=46031",
            peer_probe_result=(True, "foreign loopback probe closed/refused (RC=1)"),
        )
        self.assertEqual(status if False else blocked, "BLOCKED", reason)
        self.assertIn("missing same-UID", reason)

        fail, _, _, _, reason = evaluate_cell_evidence(
            cell,
            log_text="Registration Ok\nrelay_port=46031",
            peer_probe_result=(True, "foreign loopback probe closed/refused (RC=1)"),
            peer_probe_same_uid_result=(False, "connection refused"),
        )
        self.assertEqual(fail, "FAIL", reason)
        self.assertIn("same-UID control unexpectedly refused", reason)

        fail_foreign, _, _, _, reason = evaluate_cell_evidence(
            cell,
            log_text="Registration Ok\nrelay_port=46031",
            peer_probe_result=(False, "foreign loopback socket received SIP response (NOT refused)"),
            peer_probe_same_uid_result=(True, "same-UID probe connected"),
        )
        self.assertEqual(fail_foreign, "FAIL", reason)
        self.assertIn("NOT refused", reason)

    def test_runner_apk_lib_check_and_secrets_loader(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            apk = Path(td) / "test.apk"
            with zipfile.ZipFile(apk, "w") as zf:
                zf.writestr("lib/arm64-v8a/liblinphone.so", b"x")
            self.assertTrue(apk_has_native_lib(apk, "liblinphone.so"))
            self.assertFalse(apk_has_native_lib(apk, "libbaresip.so"))

            sec = Path(td) / "creds.json"
            sec.write_text(json.dumps({"socks_host": "proxy.example", "socks_port": 443}), encoding="utf-8")
            loaded = load_secrets_file(sec)
            self.assertEqual(loaded["socks_port"], "443")

    def test_loopback_peer_probe_evidence_bundle_is_parsed(self) -> None:
        # Offline re-audit path: runner reads logcat.txt + peer_probe.json evidence bundle.
        from scripts.net_matrix.runner import _run_remote_or_local_evidence
        cell = get_cell("linphone__socks-turn-only__loopback-peer-refused")
        with tempfile.TemporaryDirectory() as td:
            out = Path(td) / cell.cell_id
            out.mkdir(parents=True)
            (out / "logcat.txt").write_text("Registration Ok\nrelay_port=46031\n", encoding="utf-8")
            (out / "peer_probe.json").write_text(json.dumps({
                "refused": True,
                "detail": "foreign loopback probe closed/refused (RC=1)",
                "same_uid_allowed": True,
                "same_uid_detail": "same-UID probe connected and read SIP OPTIONS",
            }), encoding="utf-8")
            res = _run_remote_or_local_evidence(
                cell, mode="synthetic", seat="138", apk_path=None, secrets_map={}, out_dir=out, dry_run=False,
            )
            self.assertEqual(res.status, "PASS", res.reason)
            self.assertIn("same-UID control allowed", res.reason)


if __name__ == "__main__":
    unittest.main()
