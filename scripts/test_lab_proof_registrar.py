#!/usr/bin/env python3
"""CI cover for the lab-proof SIP registrar (scripts/lab-proof/sip_lab_registrar.py).

The registrar is the incoming-call source of the #844 ring proof. Its protocol
logic is exercised here over a loopback socket with a fake SIP client, so the
proof harness is checked without an emulator.
"""

import importlib.util
import pathlib
import re
import socket
import struct
import time
import unittest

MODULE = pathlib.Path(__file__).resolve().parent / "lab-proof" / "sip_lab_registrar.py"


def load():
    spec = importlib.util.spec_from_file_location("sip_lab_registrar", MODULE)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def free_media_port():
    """An even port whose successor is free too (RTP, RTCP)."""
    while True:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as a, \
                socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as b:
            a.bind(("", 0))
            port = a.getsockname()[1]
            try:
                b.bind(("", port + 1))
            except OSError:
                continue
            if port % 2 == 0:
                return port


class FakePhone:
    """A registered SIP client that reads raw bytes, so framing is not assumed."""

    def __init__(self, module, udp):
        self.registrar = module.SipLabRegistrar(port=0, udp=udp)
        self.registrar.start()
        self.registrar.port = self.registrar._sock.getsockname()[1]
        kind = socket.SOCK_DGRAM if udp else socket.SOCK_STREAM
        self.sip = socket.socket(socket.AF_INET, kind)
        self.sip.settimeout(5)
        self.sip.connect(("127.0.0.1", self.registrar.port))
        self.rtp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.rtcp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        for sock in (self.rtp, self.rtcp):
            sock.bind(("127.0.0.1", 0))
            sock.settimeout(2)
        self.sip.sendall(
            b"REGISTER sip:127.0.0.1 SIP/2.0\r\nVia: SIP/2.0/TCP 127.0.0.1:5070;branch=z9hG4bK-r\r\n"
            b"From: <sip:ringa@127.0.0.1>;tag=f\r\nTo: <sip:ringa@127.0.0.1>\r\nCall-ID: r1\r\n"
            b"CSeq: 1 REGISTER\r\nContact: <sip:ringa@127.0.0.1:5070>\r\nContent-Length: 0\r\n\r\n")
        assert self.sip.recv(65535).startswith(b"SIP/2.0 200")

    def close(self):
        self.registrar.stop()
        for sock in (self.sip, self.rtp, self.rtcp):
            sock.close()

    def respond(self, request, sdp=b""):
        lines = [b"SIP/2.0 200 OK"]
        for name in (b"Via", b"From", b"To", b"Call-ID", b"CSeq"):
            value = re.search(br"(?m)^" + name + br": (.*)\r$", request).group(1)
            lines.append(name + b": " + value + (b";tag=app" if name == b"To" and b"tag=" not in value else b""))
        lines.append(b"Content-Length: %d" % len(sdp))
        self.sip.sendall(b"\r\n".join(lines) + b"\r\n\r\n" + sdp)

    def answer(self, invite):
        self.respond(invite, (
            "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\n"
            "m=audio %d RTP/AVP 0\r\na=rtcp:%d\r\n" % (
                self.rtp.getsockname()[1], self.rtcp.getsockname()[1])).encode())
        return self.sip.recv(65535)

    @staticmethod
    def quiet(sock, seconds=0.3):
        """Drain what is queued, then: does nothing more arrive?"""
        sock.settimeout(0.05)
        try:
            while True:
                sock.recv(2048)
        except socket.timeout:
            pass
        sock.settimeout(seconds)
        try:
            sock.recv(2048)
            return False
        except socket.timeout:
            return True


class SipLabRegistrarTest(unittest.TestCase):
    def test_loopback_protocol(self):
        module = load()
        self.assertEqual(module._self_test(), 0)

    def test_message_parsing(self):
        module = load()
        raw = (
            b"INVITE sip:a@127.0.0.1:15060 SIP/2.0\r\n"
            b"Via: SIP/2.0/TCP 127.0.0.1:15060;branch=z9hG4bK-1\r\n"
            b"From: <sip:caller@lab-proof.invalid>;tag=f1\r\n"
            b"To: <sip:a@127.0.0.1:15060>\r\n"
            b"Call-ID: c1\r\n"
            b"CSeq: 1 INVITE\r\n"
            b"Content-Length: 4\r\n\r\nbody"
        )
        msg = module.SipMessage(raw)
        self.assertEqual(msg.method, "INVITE")
        self.assertEqual(msg.uri_user(), "a")
        self.assertEqual(msg.header("call-id"), "c1")
        self.assertEqual(msg.body, "body")
        self.assertFalse(msg.is_response)

    def phone(self, udp):
        phone = FakePhone(load(), udp)
        self.addCleanup(phone.close)
        return phone

    def test_invite_is_complete_on_the_wire(self):
        # RFC 3261 section 7: an empty line separates headers and body. Checked
        # on received bytes: a "starts with INVITE" check passed without it.
        for udp in (False, True):
            for media in (False, True):
                with self.subTest(udp=udp, media=media):
                    phone = self.phone(udp)
                    call = phone.registrar.invite("ringa", sdp_port=free_media_port(), start_media=media)
                    raw = phone.sip.recv(65535)
                    head, blank, body = raw.partition(b"\r\n\r\n")
                    self.assertEqual(blank, b"\r\n\r\n")
                    self.assertTrue(body.startswith(b"v=0\r\n"), body[:20])
                    self.assertNotIn(b"v=0", head)
                    self.assertEqual(int(re.search(br"Content-Length: (\d+)", head).group(1)), len(body))
                    self.assertEqual(call.media is not None, media)

    def test_media_is_valid_and_goes_to_the_answered_ports(self):
        for udp in (False, True):
            with self.subTest(udp=udp):
                phone = self.phone(udp)
                offered = free_media_port()
                call = phone.registrar.invite("ringa", sdp_port=offered, start_media=True)
                invite = phone.sip.recv(65535)
                self.assertIn(b"m=audio %d " % offered, invite)
                self.assertTrue(FakePhone.quiet(phone.rtp, 0.1), "media before the answer")
                phone.rtp.settimeout(2)
                self.assertTrue(phone.answer(invite).startswith(b"ACK "))
                first, second = phone.rtp.recv(2048), phone.rtp.recv(2048)
                b0, pt, seq, ts, ssrc = struct.unpack("!BBHII", first[:12])
                self.assertEqual((b0 >> 6, pt & 0x7F, len(first)), (2, 0, 172))
                self.assertEqual(struct.unpack("!BBHII", second[:12]),
                                 (0x80, 0, (seq + 1) & 0xFFFF, (ts + 160) & 0xFFFFFFFF, ssrc))
                report = phone.rtcp.recv(2048)
                types = []
                while report:
                    b0, kind, words = struct.unpack("!BBH", report[:4])
                    self.assertEqual(b0 >> 6, 2)
                    self.assertGreaterEqual(len(report), 4 * (words + 1))
                    types.append(kind)
                    report = report[4 * (words + 1):]
                self.assertEqual(types, [200, 202])
                phone.rtp.sendto(first, ("127.0.0.1", offered))
                deadline = time.time() + 2
                while call.media.rtp_received == 0 and time.time() < deadline:
                    time.sleep(0.01)
                self.assertEqual(call.media.rtp_received, 1)

    def test_rtp_only_stop_then_full_stop_then_bye(self):
        phone = self.phone(udp=True)
        call = phone.registrar.invite("ringa", sdp_port=free_media_port(), start_media=True)
        call.media.rtcp_interval = 0.05
        phone.answer(phone.sip.recv(65535))
        phone.rtp.recv(2048)
        call.media.stop_rtp()
        self.assertTrue(FakePhone.quiet(phone.rtp))
        phone.rtcp.settimeout(2)
        phone.rtcp.recv(2048)       # RTCP goes on
        phone.registrar.stop_media(call)
        self.assertTrue(FakePhone.quiet(phone.rtcp))
        self.assertTrue(phone.registrar.registered("ringa"))
        # No SIP was sent by stopping media: the next request is our BYE.
        self.assertIsNone(phone.registrar.bye(call, timeout=0.1), "INVITE's 200 taken for the BYE's")
        bye = phone.sip.recv(65535)
        self.assertTrue(bye.startswith(b"BYE "), bye[:20])
        self.assertIn(b";tag=app", bye)
        phone.respond(bye)
        self.assertEqual(phone.registrar.bye(call), 200)

    def test_app_hangup_is_answered(self):
        phone = self.phone(udp=True)
        phone.sip.sendall(b"BYE sip:caller@127.0.0.1 SIP/2.0\r\nVia: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-b\r\n"
                          b"From: <sip:ringa@127.0.0.1>;tag=app\r\nTo: <sip:caller@127.0.0.1>;tag=x\r\n"
                          b"Call-ID: c9\r\nCSeq: 2 BYE\r\nContent-Length: 0\r\n\r\n")
        self.assertTrue(phone.sip.recv(65535).startswith(b"SIP/2.0 200"))

    def test_answer_media_parsing(self):
        parse = load()._answer_media
        self.assertEqual(parse("v=0\r\nc=IN IP4 10.0.0.1\r\nm=audio 4000 RTP/AVP 0\r\n"), ("10.0.0.1", 4000, 4001))
        self.assertEqual(parse("v=0\r\nc=IN IP4 10.0.0.1\r\nm=audio 4000 RTP/AVP 0\r\nc=IN IP4 10.0.0.2\r\n"
                               "a=rtcp:35934\r\n"), ("10.0.0.2", 4000, 35934))
        self.assertIsNone(parse("v=0\r\nc=IN IP4 10.0.0.1\r\nm=audio 0 RTP/AVP 0\r\n"))
        self.assertIsNone(parse(""))


if __name__ == "__main__":
    unittest.main()
