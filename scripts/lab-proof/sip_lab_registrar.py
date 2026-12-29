#!/usr/bin/env python3
"""Minimal SIP registrar and incoming-call originator for the lab ring proof.

Why this exists: proving the per-account ring policy (#844) end to end needs an
incoming SIP call on the emulator, but a second handset or the lab PBX would
bring account provisioning, TLS trust and PBX credentials into a ring test.
Instead the app under test registers over plain SIP/TCP to this server through
`adb reverse tcp:PORT tcp:PORT` (the emulator's 127.0.0.1:PORT is the adb
host's 127.0.0.1:PORT), using the debug SIP fixture with dummy credentials. The
proof driver then asks this server to send a real INVITE to one registered
account, observes the app's ring decision in logcat, and cancels the call.

Scope and honesty:
- REGISTER, OPTIONS, CANCEL, BYE, ACK and responses to our INVITE are handled;
  anything else is answered 405.
- It is a test double, not a PBX: no authentication, no SDP negotiation beyond
  a syntactically valid offer. Media is off unless a call asks for it, and is
  then PCMU silence with RTCP reports (#1297 media-loss proofs).
- It only ever talks to a loopback fixture account in a debug lab build. It
  carries no real credentials and must never be pointed at a production SIP
  account.
"""

from __future__ import annotations

import argparse
import random
import re
import socket
import string
import struct
import sys
import threading
import time

CRLF = "\r\n"
# The caller is never an EvenSteven account: a distinct domain avoids any
# self-call/loop detection in the app while the Via stays reachable.
CALLER_DOMAIN = "lab-proof.invalid"


def _token(n: int = 8) -> str:
    return "".join(random.choice(string.ascii_lowercase + string.digits) for _ in range(n))


class SipMessage:
    """One parsed SIP message (request or response)."""

    def __init__(self, raw: bytes):
        text = raw.decode("utf-8", "replace")
        head, _, body = text.partition("\r\n\r\n")
        lines = head.split("\r\n")
        self.start_line = lines[0] if lines else ""
        self.headers: list[tuple[str, str]] = []
        for line in lines[1:]:
            if line[:1] in (" ", "\t") and self.headers:
                name, value = self.headers[-1]
                self.headers[-1] = (name, value + " " + line.strip())
            elif ":" in line:
                name, value = line.split(":", 1)
                self.headers.append((name.strip(), value.strip()))
        self.body = body
        self.raw = raw

    def header(self, name: str) -> str | None:
        for key, value in self.headers:
            if key.lower() == name.lower():
                return value
        return None

    def headers_named(self, name: str) -> list[str]:
        return [value for key, value in self.headers if key.lower() == name.lower()]

    @property
    def is_response(self) -> bool:
        return self.start_line.startswith("SIP/2.0")

    @property
    def method(self) -> str:
        return "" if self.is_response else self.start_line.split(" ", 1)[0].upper()

    @property
    def status_code(self) -> int:
        parts = self.start_line.split(" ", 2)
        if self.is_response and len(parts) > 1 and parts[1].isdigit():
            return int(parts[1])
        return 0

    def uri_user(self) -> str:
        """SIP username from To (requests) or From, '' when absent."""
        for name in ("To", "From"):
            match = re.search(r"sip:([^@;>]+)@", self.header(name) or "")
            if match:
                return match.group(1)
        return ""


class _Connection:
    def __init__(self, sock: socket.socket, peer):
        self.sock = sock
        self.peer = peer
        self.lock = threading.Lock()
        self.closed = False

    def send(self, data: bytes) -> None:
        with self.lock:
            if self.closed:
                raise OSError("SIP connection is closed")
            self.sock.sendall(data)

    def close(self) -> None:
        with self.lock:
            self.closed = True
            try:
                self.sock.close()
            except OSError:
                pass


def _contact_uri(contact: str) -> str:
    """The sip: URI inside a Contact value (angle brackets and parameters removed)."""
    match = re.search(r"<([^>]+)>", contact or "")
    if match:
        return match.group(1).strip()
    return (contact or "").split(";", 1)[0].strip()


def _origin_port(header: str) -> int | None:
    """Port in a Contact/Via value (sip:user@host:PORT or host:PORT), None when absent."""
    match = re.search(r"(?:sip:[^@\s;>]*@)?(?:\[[0-9A-Fa-f:.]+\]|[0-9A-Za-z.-]+):(\d{1,5})", header or "")
    if not match:
        return None
    port = int(match.group(1))
    return port if 0 < port < 65536 else None


class _UdpConnection:
    """One UDP peer, shaped like _Connection so _handle stays transport-blind."""

    def __init__(self, sock: socket.socket, peer):
        self.sock = sock
        self.peer = peer
        self.closed = False

    def send(self, data: bytes) -> None:
        if self.closed:
            raise OSError("UDP peer is closed")
        self.sock.sendto(data, self.peer)

    def close(self) -> None:
        self.closed = True


def _answer_media(sdp: str) -> tuple[str, int, int] | None:
    """(host, RTP port, RTCP port) from an SDP answer; None without usable audio.

    RFC 3264 section 6: media goes to the address and port in the *answer*, and
    port 0 means the stream was rejected. RFC 4566 section 5.7: a media-level
    c= line overrides the session-level one. RFC 3605 section 2.1: a=rtcp names
    the RTCP port; without it RTCP uses the next higher port (RFC 3550
    section 11).
    """
    session, *sections = re.split(r"(?m)^(?=m=)", sdp)
    audio = next((part for part in sections if part.startswith("m=audio ")), "")
    port = re.match(r"m=audio (\d+)", audio)
    host = (re.search(r"(?m)^c=IN IP4 ([^\s/]+)", audio)
            or re.search(r"(?m)^c=IN IP4 ([^\s/]+)", session))
    if not port or not host or int(port.group(1)) == 0:
        return None
    rtp_port = int(port.group(1))
    rtcp = re.search(r"(?m)^a=rtcp:(\d+)", audio)
    return host.group(1), rtp_port, int(rtcp.group(1)) if rtcp else rtp_port + 1


class MediaSender:
    """PCMU silence plus RTCP reports for one call, and a count of what arrives.

    The sockets are bound when the offer goes out, because the offer promises
    that port. Sending starts with :meth:`send_to`, once the answer is known.
    Stopping media never touches the SIP dialog: no BYE, no CANCEL.
    """

    PACKET_SECONDS = 0.02           # RFC 3551 section 4.2: 20 ms default packet
    SAMPLES = 160                   # 20 ms at 8000 Hz
    SILENCE = b"\xff" * SAMPLES     # G.711 mu-law zero is 0xFF, not 0x00
    NTP_EPOCH = 2208988800          # seconds from 1900 (NTP) to 1970 (Unix)

    def __init__(self, rtp_port: int, log=None, rtcp_interval: float = 5.0):
        self._log = log or (lambda *_args: None)
        self.rtcp_interval = rtcp_interval
        self.ssrc = random.getrandbits(32)
        self.rtp_sent = self.rtcp_sent = self.rtp_received = self.rtcp_received = 0
        self.target: tuple[str, int, int] | None = None
        self._sequence = random.getrandbits(16)
        self._timestamp = random.getrandbits(32)
        self._stop = threading.Event()
        self._rtp_stop = threading.Event()
        self._thread: threading.Thread | None = None
        # All interfaces: with an emulator the peer is not on the SIP loopback.
        self._rtp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self._rtcp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            self._rtp.bind(("", rtp_port))
            self._rtcp.bind(("", rtp_port + 1))
        except OSError:
            self._rtp.close()
            self._rtcp.close()
            raise
        self._rtp.setblocking(False)
        self._rtcp.setblocking(False)

    def rtp_packet(self) -> bytes:
        """RFC 3550 section 5.1 fixed header: V=2, no CSRC, PT 0 (PCMU).

        A payload without this header reads as version 0; the app does not
        count it as media (#1297 proof run 400-intellect-1798441841).
        """
        packet = struct.pack("!BBHII", 0x80, 0, self._sequence, self._timestamp,
                             self.ssrc) + self.SILENCE
        self._sequence = (self._sequence + 1) & 0xFFFF
        self._timestamp = (self._timestamp + self.SAMPLES) & 0xFFFFFFFF
        return packet

    def rtcp_packet(self) -> bytes:
        """RFC 3550 section 6.1: a compound packet, report first, then SDES CNAME."""
        now = time.time() + self.NTP_EPOCH
        # Section 6.4.1 sender report, no report blocks: 7 words, so length 6.
        report = struct.pack("!BBHIIIIII", 0x80, 200, 6, self.ssrc, int(now),
                             int((now % 1) * 2 ** 32), self._timestamp, self.rtp_sent,
                             (self.rtp_sent * self.SAMPLES) & 0xFFFFFFFF)
        # Section 6.5: one chunk, CNAME item, null-terminated and padded to 32 bits.
        cname = b"lab-proof"
        chunk = struct.pack("!IBB", self.ssrc, 1, len(cname)) + cname + b"\0"
        chunk += b"\0" * (-len(chunk) % 4)
        return report + struct.pack("!BBH", 0x81, 202, len(chunk) // 4) + chunk

    def send_to(self, host: str, rtp_port: int, rtcp_port: int) -> None:
        """Start sending, or redirect a running sender (emulator port redirection)."""
        self.target = (host, rtp_port, rtcp_port)
        if self._thread is None:
            self._thread = threading.Thread(target=self._run, daemon=True)
            self._thread.start()
        self._log("media to %s rtp=%d rtcp=%d" % self.target)

    def stop_rtp(self) -> None:
        """Stop RTP only; RTCP continues ("no sound", not "connection lost")."""
        self._rtp_stop.set()
        self._log("media: RTP stopped, RTCP continues")

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=5)
        self._rtp.close()
        self._rtcp.close()
        self._log("media stopped: sent rtp=%d rtcp=%d, received rtp=%d rtcp=%d" % (
            self.rtp_sent, self.rtcp_sent, self.rtp_received, self.rtcp_received))

    def _run(self) -> None:
        next_rtp = next_rtcp = time.monotonic()
        while not self._stop.is_set():
            now = time.monotonic()
            host, rtp_port, rtcp_port = self.target
            if now >= next_rtp:
                next_rtp = max(next_rtp + self.PACKET_SECONDS, now)
                if not self._rtp_stop.is_set() and self._send(
                        self._rtp, self.rtp_packet(), (host, rtp_port)):
                    self.rtp_sent += 1
            if now >= next_rtcp:
                next_rtcp = now + self.rtcp_interval
                if self._send(self._rtcp, self.rtcp_packet(), (host, rtcp_port)):
                    self.rtcp_sent += 1
            self._receive()
            self._stop.wait(max(0.0, next_rtp - time.monotonic()))

    def _send(self, sock: socket.socket, data: bytes, address) -> bool:
        try:
            sock.sendto(data, address)
            return True
        except OSError as error:    # e.g. the peer's port is closed: keep trying
            self._log("media send to %s:%d failed: %s" % (*address, error))
            return False

    def _receive(self) -> None:
        for sock in (self._rtp, self._rtcp):
            while True:
                try:
                    data = sock.recv(2048)
                except BlockingIOError:
                    break
                except OSError:     # ICMP port unreachable from an earlier send
                    continue
                if len(data) < 2 or data[0] >> 6 != 2:
                    continue
                # RFC 5761 section 4: RTCP may share the RTP port; its packet
                # types occupy 192-223 of the second byte.
                if 192 <= data[1] <= 223:
                    self.rtcp_received += 1
                else:
                    self.rtp_received += 1


class _Account:
    def __init__(self, user: str, contact: str, conn, local_port: int | None = None,
                 domain: str = ""):
        self.user = user
        self.contact = contact
        self.uri = _contact_uri(contact)
        self.domain = domain
        self.conn = conn
        self.local_port = local_port
        self.registered_at = time.time()


class _Call:
    def __init__(self, user: str, call_id: str, branch: str, from_tag: str, to_uri: str,
                 conn: _Connection, cseq: int = 1):
        self.user = user
        self.call_id = call_id
        self.branch = branch
        self.from_tag = from_tag
        self.to_uri = to_uri
        self.conn = conn
        self.cseq = cseq
        self.media: MediaSender | None = None
        # Where the app wants media, from its 200 OK; None until answered.
        self.answer: tuple[str, int, int] | None = None


class SipLabRegistrar:
    """Threaded SIP-over-TCP test registrar.

    ``log`` receives short factual lines (never credentials). Use
    :meth:`start`, then :meth:`wait_registered` / :meth:`invite` /
    :meth:`cancel`, and :meth:`stop` at the end.
    """

    def __init__(self, port: int = 15060, host: str = "127.0.0.1", log=None, udp: bool = False,
                 advertise: str | None = None):
        self.port = port
        self.host = host
        self.udp = udp
        # Address written into Via/From/Contact of our requests. With an
        # emulator the server binds the host loopback but the guest reaches it
        # as 10.0.2.2, so responses must be addressed there.
        self.advertise = advertise or host
        self.transport = "UDP" if udp else "TCP"
        self._log = log or (lambda *_args: None)
        self._cond = threading.Condition()
        self._accounts: dict[str, _Account] = {}
        self._responses: dict[str, list[tuple[int, float, SipMessage]]] = {}
        self._sock: socket.socket | None = None
        self._stop = threading.Event()
        self._accept_thread: threading.Thread | None = None
        self._udp_conns: dict = {}
        self._calls: dict[str, _Call] = {}

    # -- lifecycle -------------------------------------------------------

    def start(self) -> "SipLabRegistrar":
        kind = socket.SOCK_DGRAM if self.udp else socket.SOCK_STREAM
        sock = socket.socket(socket.AF_INET, kind)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((self.host, self.port))
        if not self.udp:
            sock.listen(8)
        sock.settimeout(0.2)
        self._sock = sock
        target = self._udp_loop if self.udp else self._accept_loop
        self._accept_thread = threading.Thread(target=target, daemon=True)
        self._accept_thread.start()
        self._log("registrar listening on %s:%d/%s" % (
            self.host, self.port, "udp" if self.udp else "tcp"))
        return self

    def stop(self) -> None:
        self._stop.set()
        if self._sock is not None:
            try:
                self._sock.close()
            except OSError:
                pass
        for call in list(self._calls.values()):
            self.stop_media(call)
        with self._cond:
            for account in list(self._accounts.values()):
                account.conn.close()
            self._accounts.clear()
            self._cond.notify_all()

    # -- server internals ------------------------------------------------

    def _udp_loop(self) -> None:
        assert self._sock is not None
        while not self._stop.is_set():
            try:
                data, peer = self._sock.recvfrom(65535)
            except socket.timeout:
                continue
            except OSError:
                break
            conn = self._udp_conns.get(peer)
            if conn is None:
                conn = _UdpConnection(self._sock, peer)
                self._udp_conns[peer] = conn
            self._handle(conn, SipMessage(data))

    def _accept_loop(self) -> None:
        assert self._sock is not None
        while not self._stop.is_set():
            try:
                sock, peer = self._sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            conn = _Connection(sock, peer)
            threading.Thread(target=self._read_loop, args=(conn,), daemon=True).start()

    def _read_loop(self, conn: _Connection) -> None:
        buf = b""
        try:
            while not self._stop.is_set():
                chunk = conn.sock.recv(65535)
                if not chunk:
                    break
                buf += chunk
                while True:
                    raw, buf = self._split(buf)
                    if raw is None:
                        break
                    self._handle(conn, SipMessage(raw))
        except OSError:
            pass
        finally:
            conn.closed = True
            with self._cond:
                for user, account in list(self._accounts.items()):
                    if account.conn is conn:
                        del self._accounts[user]
                        self._log("account %s lost its connection" % user)
                self._cond.notify_all()
            conn.close()

    @staticmethod
    def _split(buf: bytes) -> tuple[bytes | None, bytes]:
        idx = buf.find(b"\r\n\r\n")
        if idx < 0:
            return None, buf
        head = buf[:idx]
        match = re.search(br"(?im)^content-length\s*:\s*(\d+)\s*$", head)
        length = int(match.group(1)) if match else 0
        end = idx + 4 + length
        if len(buf) < end:
            return None, buf
        return buf[:end], buf[end:]

    def _handle(self, conn: _Connection, msg: SipMessage) -> None:
        if msg.is_response:
            call_id = msg.header("Call-ID") or ""
            call = self._calls.get(call_id)
            if (call is not None and call.media is not None and msg.status_code == 200
                    and (msg.header("CSeq") or "").upper().endswith("INVITE")):
                self._on_answer(call, msg)
            with self._cond:
                self._responses.setdefault(call_id, []).append(
                    (msg.status_code, time.time(), msg))
                self._cond.notify_all()
            self._log("response %d for %s" % (msg.status_code, call_id[:16]))
            return
        method = msg.method
        if not method and not msg.start_line.strip():
            return                      # CRLF keepalive (RFC 5626 s4.4.1) - not a request
        if method == "REGISTER":
            self._on_register(conn, msg)
        elif method == "OPTIONS":
            conn.send(self._response(msg, 200, "OK"))
        elif method in ("CANCEL", "BYE"):
            self._log("request %s answered 200" % method)
            conn.send(self._response(msg, 200, "OK"))
        elif method == "ACK":
            self._log("ACK")
        else:
            self._log("request %s answered 405" % method)
            conn.send(self._response(msg, 405, "Method Not Allowed"))

    def _on_answer(self, call: _Call, msg: SipMessage) -> None:
        """ACK a 200 to an INVITE with media, and send media where it asks.

        RFC 3261 section 13.2.2.4: every 200, retransmissions included, gets an
        ACK. Calls without media keep the old flow, where cancel() sends it.
        """
        self._ack(call, msg.header("To") or "<%s>" % call.to_uri, "ACK")
        if call.answer is None:
            call.answer = _answer_media(msg.body)
            if call.answer is None:
                self._log("answer has no usable audio, media not started")
            else:
                call.media.send_to(*call.answer)

    def _on_register(self, conn: _Connection, msg: SipMessage) -> None:
        user = msg.uri_user()
        contacts = msg.headers_named("Contact")
        contact = contacts[0] if contacts else "sip:%s@%s:%d" % (user, self.host, self.port)
        expires_zero = msg.header("Expires") == "0" or re.search(
            r";\s*expires\s*=\s*0\b", contact.replace(" ", ""))
        local_port = _origin_port(contact) or _origin_port(msg.header("Via") or "")
        to_uri = msg.header("To") or ""
        to_match = re.search(r"sip:[^@;>]*@([^;>:]+)", to_uri)
        domain = to_match.group(1) if to_match else ""
        if expires_zero:
            with self._cond:
                self._accounts.pop(user, None)
                self._cond.notify_all()
            self._log("deregister %s" % user)
        else:
            with self._cond:
                self._accounts[user] = _Account(user, contact, conn, local_port, domain)
                self._cond.notify_all()
            self._log("register %s contact=%s local_port=%s" % (user, contact, local_port))
        conn.send(self._response(msg, 200, "OK", extra=[("Contact", contact)]))

    def _response(self, req: SipMessage, code: int, reason: str,
                  extra: list[tuple[str, str]] | None = None) -> bytes:
        lines = ["SIP/2.0 %d %s" % (code, reason)]
        for name in ("Via", "From", "To", "Call-ID", "CSeq"):
            for value in req.headers_named(name):
                if name == "To" and code > 100 and "tag=" not in value:
                    value += ";tag=" + _token()
                lines.append("%s: %s" % (name, value))
        for name, value in extra or []:
            lines.append("%s: %s" % (name, value))
        lines.append("Content-Length: 0")
        return (CRLF.join(lines) + CRLF + CRLF).encode()

    # -- driver API ------------------------------------------------------

    def registered(self, user: str) -> bool:
        with self._cond:
            account = self._accounts.get(user)
            return account is not None and not account.conn.closed

    def wait_registered(self, user: str, timeout: float = 90.0) -> bool:
        deadline = time.time() + timeout
        with self._cond:
            while time.time() < deadline:
                account = self._accounts.get(user)
                if account is not None and not account.conn.closed:
                    return True
                self._cond.wait(min(0.5, max(0.0, deadline - time.time())))
        return False

    def account_port(self, user: str) -> int | None:
        with self._cond:
            account = self._accounts.get(user)
        return account.local_port if account else None

    def invite(self, user: str, sdp_port: int = 40000, target_port: int | None = None,
               start_media: bool = False, media_host: str | None = None) -> _Call:
        """Send an INVITE. ``start_media``: real RTP/RTCP from ``sdp_port`` (RTCP on
        the next port) as soon as the app answers. ``media_host``: address offered
        for media when it is not the SIP host."""
        with self._cond:
            account = self._accounts.get(user)
        if account is None or account.conn.closed:
            raise RuntimeError("account %r is not registered" % user)
        conn = account.conn
        if target_port:
            # The app listens on its own port; adb forward makes it reachable
            # from here. A fresh connection is a normal inbound transport
            # (an INVITE on the app's outbound registration connection is
            # answered 481 by liblinphone).
            sock = socket.create_connection((self.host, target_port), timeout=5)
            conn = _Connection(sock, (self.host, target_port))
            threading.Thread(target=self._read_loop, args=(conn,), daemon=True).start()
        call_id = _token(16) + "@" + self.advertise
        branch = "z9hG4bK-" + _token(12)
        from_tag = _token(8)
        to_uri = "sip:%s@%s" % (user, account.domain) if account.domain else (
            account.uri or "sip:%s@%s:%d" % (user, self.host, self.port))
        call = _Call(user, call_id, branch, from_tag, to_uri, conn)
        if start_media:
            call.media = MediaSender(sdp_port, self._log)
        self._calls[call_id] = call
        media_host = media_host or self.host
        sdp = CRLF.join([
            "v=0",
            "o=- 1 1 IN IP4 %s" % media_host,
            "s=EvenSteven lab proof",
            "c=IN IP4 %s" % media_host,
            "t=0 0",
            "m=audio %d RTP/AVP 0" % sdp_port,
            "a=rtpmap:0 PCMU/8000",
        ]) + CRLF
        message = CRLF.join([
            "INVITE %s SIP/2.0" % to_uri,
            "Via: SIP/2.0/%s %s:%d;branch=%s;rport" % (self.transport, self.advertise, self.port, branch),
            "Max-Forwards: 70",
            'From: "Lab proof caller" <sip:caller@%s>;tag=%s' % (CALLER_DOMAIN, from_tag),
            "To: <%s>" % to_uri,
            "Call-ID: %s" % call_id,
            "CSeq: %d INVITE" % call.cseq,
            "Contact: <sip:caller@%s:%d>" % (self.advertise, self.port),
            "User-Agent: EvenSteven-lab-proof",
            "Allow: INVITE, ACK, CANCEL, OPTIONS, BYE",
            "Content-Type: application/sdp",
            "Content-Length: %d" % len(sdp.encode()),
            # RFC 3261 section 7: "The empty line MUST be present even if the
            # message-body is not." It ends the headers; without it "v=0" reads
            # as one more header line and the app never sees a complete INVITE.
            "",
        ]) + CRLF + sdp
        conn.send(message.encode())
        self._log("INVITE sent user=%s call-id=%s target=%s" % (
            user, call_id[:16], "forward:%d" % target_port if target_port else "registration-connection"))
        return call

    def stop_media(self, call: _Call) -> None:
        """Stop RTP and RTCP of ``call``; the SIP dialog and registration stay up."""
        media, call.media = call.media, None
        if media is not None:
            media.stop()

    def bye(self, call: _Call, timeout: float = 10.0) -> int | None:
        """End an answered call from the far side; the final response code, or None.

        Media is left alone, so the app's badge is whatever its watchdog last
        showed when the BYE arrived (#1297 engine-first end).
        """
        self._bye(call, self._to_header(call))
        # The INVITE's own 200 has the same Call-ID: match the response by CSeq.
        deadline = time.time() + timeout
        with self._cond:
            while True:
                for code, _ts, msg in self._responses.get(call.call_id, []):
                    if code >= 200 and (msg.header("CSeq") or "").upper().endswith("BYE"):
                        return code
                if time.time() >= deadline:
                    return None
                self._cond.wait(min(0.5, max(0.0, deadline - time.time())))

    def responses(self, call_id: str) -> list[int]:
        with self._cond:
            return [code for code, _ts, _msg in self._responses.get(call_id, [])]

    def wait_response(self, call_id: str, codes: tuple[int, ...], timeout: float = 10.0) -> int | None:
        deadline = time.time() + timeout
        with self._cond:
            while time.time() < deadline:
                for code, _ts, _msg in self._responses.get(call_id, []):
                    if code in codes:
                        return code
                self._cond.wait(min(0.5, max(0.0, deadline - time.time())))
        return None

    def cancel(self, call: _Call) -> None:
        """CANCEL the INVITE, then complete the transaction (ACK 487, or BYE a 200)."""
        to_header = self._to_header(call)
        if 200 in self.responses(call.call_id):
            self._ack(call, to_header, "ACK")
            self._bye(call, to_header)
            return
        cancel = CRLF.join([
            "CANCEL %s SIP/2.0" % call.to_uri,
            "Via: SIP/2.0/%s %s:%d;branch=%s;rport" % (self.transport, self.advertise, self.port, call.branch),
            "Max-Forwards: 70",
            'From: "Lab proof caller" <sip:caller@%s>;tag=%s' % (CALLER_DOMAIN, call.from_tag),
            "To: <%s>" % call.to_uri,
            "Call-ID: %s" % call.call_id,
            "CSeq: %d CANCEL" % call.cseq,
            "Content-Length: 0",
        ]) + CRLF + CRLF
        try:
            call.conn.send(cancel.encode())
        except OSError:
            return
        self.wait_response(call.call_id, (487,), timeout=5.0)
        self._ack(call, to_header, "ACK")
        self._log("CANCEL sent user=%s call-id=%s" % (call.user, call.call_id[:16]))

    def _to_header(self, call: _Call) -> str:
        """To with the app's tag, once a response carried one."""
        with self._cond:
            for code, _ts, msg in self._responses.get(call.call_id, []):
                if code > 100 and msg.header("To"):
                    return msg.header("To") or ""
        return "<%s>" % call.to_uri

    def _bye(self, call: _Call, to_header: str) -> None:
        bye = CRLF.join([
            "BYE %s SIP/2.0" % call.to_uri,
            "Via: SIP/2.0/%s %s:%d;branch=z9hG4bK-%s" % (self.transport, self.advertise, self.port, _token(12)),
            "Max-Forwards: 70",
            'From: "Lab proof caller" <sip:caller@%s>;tag=%s' % (CALLER_DOMAIN, call.from_tag),
            "To: %s" % to_header,
            "Call-ID: %s" % call.call_id,
            "CSeq: 2 BYE",
            "Content-Length: 0",
        ]) + CRLF + CRLF
        try:
            call.conn.send(bye.encode())
        except OSError:
            pass

    def _ack(self, call: _Call, to_header: str, method: str) -> None:
        ack = CRLF.join([
            "ACK %s SIP/2.0" % call.to_uri,
            "Via: SIP/2.0/%s %s:%d;branch=%s;rport" % (self.transport, self.advertise, self.port, call.branch),
            "Max-Forwards: 70",
            'From: "Lab proof caller" <sip:caller@%s>;tag=%s' % (CALLER_DOMAIN, call.from_tag),
            "To: %s" % to_header,
            "Call-ID: %s" % call.call_id,
            "CSeq: %d %s" % (call.cseq, method),
            "Content-Length: 0",
        ]) + CRLF + CRLF
        try:
            call.conn.send(ack.encode())
        except OSError:
            pass


def _self_test() -> int:
    """Loopback test of the registrar with a fake SIP client (no emulator)."""
    import threading as _threading

    failures = []

    def check(name, condition, detail=""):
        if condition:
            print("PASS %s" % name)
        else:
            failures.append(name)
            print("FAIL %s %s" % (name, detail))

    registrar = SipLabRegistrar(port=0, log=lambda *_a: None)
    registrar.start()
    port = registrar._sock.getsockname()[1]
    client = socket.create_connection(("127.0.0.1", port), timeout=5)

    register = (
        "REGISTER sip:127.0.0.1:%d SIP/2.0\r\n"
        "Via: SIP/2.0/TCP 127.0.0.1:5070;branch=z9hG4bK-a1\r\n"
        "From: <sip:ringa@127.0.0.1:%d>;tag=f1\r\n"
        "To: <sip:ringa@127.0.0.1:%d>\r\n"
        "Call-ID: reg-1\r\n"
        "CSeq: 1 REGISTER\r\n"
        "Contact: <sip:ringa@127.0.0.1:5070;transport=tcp>\r\n"
        "Expires: 3600\r\n"
        "Content-Length: 0\r\n\r\n" % (port, port, port)
    ).encode()
    client.sendall(register)
    data = client.recv(65535).decode()
    check("REGISTER answered 200", data.startswith("SIP/2.0 200"), data.split("\r\n")[0])
    check("REGISTER echoes Contact", "Contact: <sip:ringa@127.0.0.1:5070;transport=tcp>" in data)
    check("account registered", registrar.registered("ringa"))

    result = {}

    def invite_and_cancel():
        call = registrar.invite("ringa")
        result["call"] = call
        registrar.wait_response(call.call_id, (180,), timeout=5)
        registrar.cancel(call)

    worker = _threading.Thread(target=invite_and_cancel)
    worker.start()
    client.settimeout(5)
    incoming = client.recv(65535).decode()
    check("INVITE reached the client", incoming.startswith("INVITE sip:ringa@"), incoming[:40])
    call_id = re.search(r"Call-ID: (\S+)", incoming).group(1)
    branch = re.search(r"branch=(\S+?);", incoming).group(1)
    from_tag = re.search(r"From: .*tag=(\S+)", incoming).group(1)
    to_uri = re.search(r"To: <([^>]+)>", incoming).group(1)
    ringing = (
        "SIP/2.0 180 Ringing\r\n"
        "Via: SIP/2.0/TCP 127.0.0.1:%d;branch=%s;rport\r\n"
        "From: <sip:caller@127.0.0.1:%d>;tag=%s\r\n"
        "To: <%s>;tag=t1\r\n"
        "Call-ID: %s\r\n"
        "CSeq: 1 INVITE\r\n"
        "Content-Length: 0\r\n\r\n" % (port, branch, port, from_tag, to_uri, call_id)
    ).encode()
    client.sendall(ringing)
    cancel = client.recv(65535).decode()
    check("CANCEL reached the client", cancel.startswith("CANCEL sip:ringa@"), cancel[:40])
    client.sendall((
        "SIP/2.0 200 OK\r\n"
        "Via: SIP/2.0/TCP 127.0.0.1:%d;branch=%s;rport\r\n"
        "From: <sip:caller@127.0.0.1:%d>;tag=%s\r\n"
        "To: <%s>\r\n"
        "Call-ID: %s\r\n"
        "CSeq: 1 CANCEL\r\n"
        "Content-Length: 0\r\n\r\n" % (port, branch, port, from_tag, to_uri, call_id)
    ).encode())
    client.sendall((
        "SIP/2.0 487 Request Terminated\r\n"
        "Via: SIP/2.0/TCP 127.0.0.1:%d;branch=%s;rport\r\n"
        "From: <sip:caller@127.0.0.1:%d>;tag=%s\r\n"
        "To: <%s>;tag=t1\r\n"
        "Call-ID: %s\r\n"
        "CSeq: 1 INVITE\r\n"
        "Content-Length: 0\r\n\r\n" % (port, branch, port, from_tag, to_uri, call_id)
    ).encode())
    ack = client.recv(65535).decode()
    check("ACK sent after 487", ack.startswith("ACK sip:ringa@"), ack[:40])
    worker.join(10)
    client.close()
    registrar.stop()
    print("self-test: %d failure(s)" % len(failures))
    return 1 if failures else 0


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--port", type=int, default=15060)
    parser.add_argument("--self-test", action="store_true",
                        help="loopback protocol test with a fake client; no emulator")
    args = parser.parse_args(argv)
    if args.self_test:
        return _self_test()
    registrar = SipLabRegistrar(port=args.port, log=lambda line: print(line, flush=True))
    registrar.start()
    print("serving; ctrl-c to stop", flush=True)
    try:
        while True:
            time.sleep(1)
    except KeyboardInterrupt:
        pass
    finally:
        registrar.stop()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
