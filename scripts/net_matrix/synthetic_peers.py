"""Controlled synthetic network-path peers for emulator & loopback tests (issue #481).

Pure Python 3 standard library (+ ``openssl`` CLI for ephemeral test CA/certs).
Provides:
- RFC 1928/1929 SOCKS5 proxy (optional TLS wrapper, fault injection, zero password logging)
- RFC 5766/8656 TURN relay (UDP or TCP/TLS framed, Allocate/Refresh/CreatePermission/
  ChannelBind/Send/Data/ChannelData, optional long-term auth, refuse fault, counts)
- Framed SIP/TLS registrar + SDP + UDP RTP echo server (tracks re-INVITE & RX/TX counts).
  Answers an SDES-SRTP offer with SDES-SRTP (RFC 4568, RFC 3711) and re-encrypts the echo
- Captive portal HTTP responder (302 redirect on /generate_204)
"""

from __future__ import annotations

import argparse
import base64
import ctypes
import ctypes.util
from dataclasses import dataclass, field
import hashlib
import hmac
import json
from pathlib import Path
import re
import secrets
import socket
import ssl
import struct
import subprocess
import threading
import time
from typing import Any

STUN_MAGIC = b"\x21\x12\xa4\x42"
STUN_MAGIC_INT = 0x2112A442

ATTR_USERNAME = 0x0006
ATTR_MESSAGE_INTEGRITY = 0x0008
ATTR_ERROR_CODE = 0x0009
ATTR_CHANNEL_NUMBER = 0x000C
ATTR_LIFETIME = 0x000D
ATTR_XOR_PEER_ADDRESS = 0x0012
ATTR_DATA = 0x0013
ATTR_REALM = 0x0014
ATTR_NONCE = 0x0015
ATTR_XOR_RELAYED_ADDRESS = 0x0016
ATTR_REQUESTED_TRANSPORT = 0x0019
ATTR_XOR_MAPPED_ADDRESS = 0x0020


def generate_synthetic_ca(out_dir: str | Path, san_hosts: list[str] | None = None) -> dict[str, Path]:
    """Generate an ephemeral self-signed CA + server certificate via openssl."""
    d = Path(out_dir)
    d.mkdir(parents=True, exist_ok=True)
    ca_key, ca_crt = d / "ca.key", d / "ca.pem"
    srv_key, srv_csr, srv_crt = d / "server.key", d / "server.csr", d / "server.pem"
    ext = d / "server.ext"
    hosts = san_hosts or ["127.0.0.1", "localhost"]
    sans = []
    for h in hosts:
        is_ip = bool(re.match(r"^[0-9.]+$", h) or ":" in h)
        sans.append(f"IP:{h}" if is_ip else f"DNS:{h}")
    ext.write_text(
        f"subjectAltName={','.join(sans)}\n"
        "basicConstraints=critical,CA:FALSE\n"
        "keyUsage=critical,digitalSignature,keyEncipherment\n"
        "extendedKeyUsage=serverAuth\n"
        "subjectKeyIdentifier=hash\n"
        "authorityKeyIdentifier=keyid,issuer\n",
        encoding="utf-8",
    )

    subprocess.run(
        [
            "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
            "-keyout", str(ca_key), "-out", str(ca_crt), "-days", "2",
            "-subj", "/CN=EvenSteven-Synthetic-Test-CA",
            "-addext", "basicConstraints=critical,CA:TRUE",
            "-addext", "keyUsage=critical,keyCertSign,cRLSign",
            "-addext", "subjectKeyIdentifier=hash",
        ],
        check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    subprocess.run(
        [
            "openssl", "req", "-newkey", "rsa:2048", "-nodes",
            "-keyout", str(srv_key), "-out", str(srv_csr),
            "-subj", f"/CN={hosts[0]}",
        ],
        check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    subprocess.run(
        [
            "openssl", "x509", "-req", "-in", str(srv_csr),
            "-CA", str(ca_crt), "-CAkey", str(ca_key), "-CAcreateserial",
            "-out", str(srv_crt), "-days", "2", "-extfile", str(ext),
        ],
        check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    srv_key.chmod(0o600)
    ca_key.chmod(0o600)
    return {"ca_cert": ca_crt, "server_cert": srv_crt, "server_key": srv_key}


def _recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError("socket closed")
        buf.extend(chunk)
    return bytes(buf)


def _pipe(src: socket.socket, dst: socket.socket) -> None:
    try:
        while True:
            data = src.recv(16384)
            if not data:
                break
            dst.sendall(data)
    except OSError:
        pass
    finally:
        for s in (src, dst):
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass


class Socks5Server:
    """Controlled RFC 1928/1929 SOCKS5 proxy with optional TLS and fault modes."""

    def __init__(
        self,
        host: str = "127.0.0.1",
        port: int = 0,
        *,
        username: str = "",
        password: str = "",
        require_auth: bool = True,
        tls_context: ssl.SSLContext | None = None,
        fault: str = "normal",
    ) -> None:
        self.host = host
        self.username = username
        self.password = password
        self.require_auth = require_auth
        self.tls_context = tls_context
        self.fault = fault  # normal | auth_fail | connect_refuse
        self._sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._sock.settimeout(0.2)
        self._sock.bind((host, port))
        self._sock.listen(64)
        self.port: int = self._sock.getsockname()[1]
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._active: list[socket.socket] = []
        self.events: list[dict[str, Any]] = []
        self._thread = threading.Thread(target=self._serve, daemon=True)

    def start(self) -> "Socks5Server":
        self._thread.start()
        return self

    def _record(self, event: str, **fields: Any) -> None:
        # Never record passwords.
        fields.pop("password", None)
        with self._lock:
            self.events.append({"ts": time.time(), "event": event, **fields})

    def kill_active(self) -> int:
        """Close all currently open proxied sockets (mid-call SOCKS death test)."""
        with self._lock:
            conns = list(self._active)
            self._active.clear()
        for c in conns:
            try:
                c.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                c.close()
            except OSError:
                pass
        self._record("kill_active", count=len(conns))
        return len(conns)

    def stop(self) -> None:
        self._stop.set()
        try:
            self._sock.close()
        except OSError:
            pass
        self.kill_active()
        self._thread.join(timeout=2)

    def _serve(self) -> None:
        while not self._stop.is_set():
            try:
                raw, addr = self._sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            t = threading.Thread(target=self._handle, args=(raw, addr), daemon=True)
            t.start()

    def _handle(self, raw: socket.socket, addr: tuple[str, int]) -> None:
        conn: socket.socket = raw
        upstream: socket.socket | None = None
        try:
            if self.tls_context is not None:
                conn = self.tls_context.wrap_socket(raw, server_side=True)
            conn.settimeout(15.0)
            ver, nmethods = struct.unpack("!BB", _recv_exact(conn, 2))
            if ver != 5:
                return
            methods = _recv_exact(conn, nmethods)
            if self.require_auth:
                if 2 not in methods:
                    conn.sendall(b"\x05\xff")
                    self._record("auth_method_refused", client=addr[0])
                    return
                conn.sendall(b"\x05\x02")
                aver, ulen = struct.unpack("!BB", _recv_exact(conn, 2))
                if aver != 1:
                    conn.sendall(b"\x01\x01")
                    return
                user = _recv_exact(conn, ulen).decode("utf-8", "replace")
                plen = struct.unpack("!B", _recv_exact(conn, 1))[0]
                pw = _recv_exact(conn, plen).decode("utf-8", "replace")
                ok = (
                    self.fault != "auth_fail"
                    and hmac.compare_digest(user, self.username)
                    and hmac.compare_digest(pw, self.password)
                )
                if not ok:
                    conn.sendall(b"\x01\x01")
                    self._record("auth_fail", client=addr[0], user=user)
                    return
                conn.sendall(b"\x01\x00")
                self._record("auth_ok", client=addr[0], user=user)
            else:
                if 0 not in methods:
                    conn.sendall(b"\x05\xff")
                    return
                conn.sendall(b"\x05\x00")

            ver, cmd, _rsv, atyp = struct.unpack("!BBBB", _recv_exact(conn, 4))
            if ver != 5 or cmd != 1:
                conn.sendall(b"\x05\x07\x00\x01\x00\x00\x00\x00\x00\x00")
                return
            if atyp == 1:
                target_host = socket.inet_ntop(socket.AF_INET, _recv_exact(conn, 4))
            elif atyp == 3:
                dlen = struct.unpack("!B", _recv_exact(conn, 1))[0]
                target_host = _recv_exact(conn, dlen).decode("utf-8", "replace")
            elif atyp == 4:
                target_host = socket.inet_ntop(socket.AF_INET6, _recv_exact(conn, 16))
            else:
                conn.sendall(b"\x05\x08\x00\x01\x00\x00\x00\x00\x00\x00")
                return
            target_port = struct.unpack("!H", _recv_exact(conn, 2))[0]

            if self.fault == "connect_refuse":
                conn.sendall(b"\x05\x02\x00\x01\x00\x00\x00\x00\x00\x00")
                self._record("connect_refused", target=target_host, port=target_port)
                return

            try:
                upstream = socket.create_connection((target_host, target_port), timeout=8.0)
            except OSError:
                conn.sendall(b"\x05\x05\x00\x01\x00\x00\x00\x00\x00\x00")
                self._record("connect_failed", target=target_host, port=target_port)
                return

            conn.settimeout(None)
            upstream.settimeout(None)
            with self._lock:
                self._active.extend((conn, upstream))
            conn.sendall(b"\x05\x00\x00\x01\x00\x00\x00\x00\x00\x00")
            self._record("connect_ok", target=target_host, port=target_port)
            t1 = threading.Thread(target=_pipe, args=(conn, upstream), daemon=True)
            t2 = threading.Thread(target=_pipe, args=(upstream, conn), daemon=True)
            t1.start()
            t2.start()
            t1.join()
            t2.join()
            self._record("tunnel_closed", target=target_host, port=target_port)
        except (OSError, EOFError, ssl.SSLError, struct.error):
            pass
        finally:
            for s in (conn, upstream):
                if s is not None:
                    with self._lock:
                        if s in self._active:
                            self._active.remove(s)
                    try:
                        s.close()
                    except OSError:
                        pass


def _stun_attr(atype: int, val: bytes) -> bytes:
    pad = (-len(val)) % 4
    return struct.pack("!HH", atype, len(val)) + val + (b"\x00" * pad)


def _xor_addr(ip: str, port: int) -> bytes:
    packed = socket.inet_pton(socket.AF_INET, ip)
    xport = port ^ (STUN_MAGIC_INT >> 16)
    xip = bytes(a ^ b for a, b in zip(packed, STUN_MAGIC))
    return struct.pack("!BBH", 0, 1, xport) + xip


def _parse_stun_attrs(msg: bytes) -> tuple[int, bytes, dict[int, bytes], int | None]:
    if len(msg) < 20 or msg[4:8] != STUN_MAGIC:
        raise ValueError("not a STUN/TURN message")
    msg_type, msg_len = struct.unpack_from("!HH", msg, 0)
    tx_id = msg[8:20]
    attrs: dict[int, bytes] = {}
    mi_offset: int | None = None
    off = 20
    end = min(len(msg), 20 + msg_len)
    while off + 4 <= end:
        atype, alen = struct.unpack_from("!HH", msg, off)
        if atype == ATTR_MESSAGE_INTEGRITY:
            mi_offset = off
        attrs[atype] = msg[off + 4 : off + 4 + alen]
        off += 4 + alen + ((-alen) % 4)
    return msg_type, tx_id, attrs, mi_offset


def _stun_build(msg_type: int, tx_id: bytes, attrs: list[tuple[int, bytes]], integrity_key: bytes | None = None) -> bytes:
    body = b"".join(_stun_attr(t, v) for t, v in attrs)
    if integrity_key is not None:
        hdr = struct.pack("!HH", msg_type, len(body) + 24) + STUN_MAGIC + tx_id
        mac = hmac.new(integrity_key, hdr + body, hashlib.sha1).digest()
        body += _stun_attr(ATTR_MESSAGE_INTEGRITY, mac)
    return struct.pack("!HH", msg_type, len(body)) + STUN_MAGIC + tx_id + body


def _stun_error(msg_type: int, tx_id: bytes, code: int, reason: str) -> bytes:
    err_val = struct.pack("!BBBB", 0, 0, code // 100, code % 100) + reason.encode("utf-8")
    return _stun_build(msg_type, tx_id, [(ATTR_ERROR_CODE, err_val)])


@dataclass
class _TurnAlloc:
    relay_sock: socket.socket
    relay_port: int
    send_back: Any
    permissions: set[str] = field(default_factory=set)
    channels: dict[int, tuple[str, int]] = field(default_factory=dict)
    expires_at: float = 0.0
    closed: bool = False


class TurnServer:
    """Minimal real RFC 5766/8656 TURN relay over UDP or TCP/TLS."""

    def __init__(
        self,
        host: str = "127.0.0.1",
        port: int = 0,
        *,
        transport: str = "tcp",
        tls_context: ssl.SSLContext | None = None,
        realm: str = "evensteven.test",
        username: str = "",
        password: str = "",
        refuse_allocate: bool = False,
        lifetime_sec: int = 600,
    ) -> None:
        self.host = host
        self.transport = transport.lower()
        self.tls_context = tls_context
        self.realm = realm
        self.username = username
        self.password = password
        self.refuse_allocate = refuse_allocate
        self.lifetime_sec = lifetime_sec
        self._nonce = secrets.token_hex(8)
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._allocs: dict[str, _TurnAlloc] = {}
        self.stats: dict[str, int] = {
            "allocations": 0,
            "refreshes": 0,
            "releases": 0,
            "refused_allocations": 0,
            "relayed_rx_packets": 0,
            "relayed_tx_packets": 0,
        }
        if self.transport == "udp":
            self._udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            self._udp.settimeout(0.2)
            self._udp.bind((host, port))
            self.port = self._udp.getsockname()[1]
            self._tcp: socket.socket | None = None
            self._thread = threading.Thread(target=self._serve_udp, daemon=True)
        else:
            self._tcp = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            self._tcp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            self._tcp.settimeout(0.2)
            self._tcp.bind((host, port))
            self._tcp.listen(64)
            self.port = self._tcp.getsockname()[1]
            self._udp = None
            self._thread = threading.Thread(target=self._serve_tcp, daemon=True)

    def _key(self) -> bytes | None:
        if not self.username:
            return None
        return hashlib.md5(f"{self.username}:{self.realm}:{self.password}".encode("utf-8")).digest()

    def start(self) -> "TurnServer":
        self._thread.start()
        return self

    def stop(self) -> None:
        self._stop.set()
        for s in (self._udp, self._tcp):
            if s is not None:
                try:
                    s.close()
                except OSError:
                    pass
        with self._lock:
            for alloc in list(self._allocs.values()):
                alloc.closed = True
                try:
                    alloc.relay_sock.close()
                except OSError:
                    pass
            self._allocs.clear()
        self._thread.join(timeout=2)

    def _serve_udp(self) -> None:
        assert self._udp is not None
        while not self._stop.is_set():
            try:
                data, addr = self._udp.recvfrom(65535)
            except socket.timeout:
                continue
            except OSError:
                break
            ckey = f"udp:{addr[0]}:{addr[1]}"
            self._dispatch_packet(data, ckey, lambda b, a=addr: self._udp.sendto(b, a))

    def _serve_tcp(self) -> None:
        assert self._tcp is not None
        while not self._stop.is_set():
            try:
                raw, addr = self._tcp.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=self._handle_tcp, args=(raw, addr), daemon=True).start()

    def _handle_tcp(self, raw: socket.socket, addr: tuple[str, int]) -> None:
        conn: socket.socket = raw
        ckey = f"tcp:{addr[0]}:{addr[1]}:{id(raw)}"
        write_lock = threading.Lock()

        def send_tcp(payload: bytes) -> None:
            with write_lock:
                conn.sendall(payload)

        try:
            if self.tls_context is not None:
                conn = self.tls_context.wrap_socket(raw, server_side=True)
            while not self._stop.is_set():
                hdr = _recv_exact(conn, 4)
                first, mlen = struct.unpack("!HH", hdr)
                if 0x4000 <= first <= 0x7FFF:
                    pad = (-mlen) % 4
                    data = _recv_exact(conn, mlen + pad)[:mlen]
                    self._dispatch_channel(ckey, first, data)
                else:
                    rest = _recv_exact(conn, 16 + mlen)
                    self._dispatch_packet(hdr + rest, ckey, send_tcp)
        except (OSError, EOFError, ssl.SSLError, struct.error):
            pass
        finally:
            self._release(ckey)
            try:
                conn.close()
            except OSError:
                pass

    def _release(self, ckey: str) -> None:
        with self._lock:
            alloc = self._allocs.pop(ckey, None)
            if alloc is not None:
                alloc.closed = True
                self.stats["releases"] += 1
        if alloc is not None:
            try:
                alloc.relay_sock.close()
            except OSError:
                pass

    def _pump_relay(self, ckey: str, alloc: _TurnAlloc) -> None:
        while not alloc.closed and not self._stop.is_set():
            try:
                data, peer = alloc.relay_sock.recvfrom(65535)
            except OSError:
                break
            with self._lock:
                if alloc.closed:
                    break
                ch = next((c for c, target in alloc.channels.items() if target == peer), None)
                self.stats["relayed_rx_packets"] += 1
            if ch is not None:
                pad = b"\x00" * ((-len(data)) % 4) if self.transport != "udp" else b""
                pkt = struct.pack("!HH", ch, len(data)) + data + pad
            else:
                tx_id = secrets.token_bytes(12)
                pkt = _stun_build(0x0017, tx_id, [(ATTR_XOR_PEER_ADDRESS, _xor_addr(peer[0], peer[1])), (ATTR_DATA, data)])
            try:
                alloc.send_back(pkt)
            except OSError:
                break

    def _dispatch_channel(self, ckey: str, ch: int, data: bytes) -> None:
        with self._lock:
            alloc = self._allocs.get(ckey)
            target = alloc.channels.get(ch) if alloc else None
        if alloc and target:
            alloc.relay_sock.sendto(data, target)
            with self._lock:
                self.stats["relayed_tx_packets"] += 1

    def _auth_ok(self, msg: bytes, attrs: dict[int, bytes], mi_offset: int | None) -> bool:
        key = self._key()
        if key is None:
            return True
        if ATTR_USERNAME not in attrs or mi_offset is None or ATTR_MESSAGE_INTEGRITY not in attrs:
            return False
        user = attrs[ATTR_USERNAME].decode("utf-8", "replace")
        if not hmac.compare_digest(user, self.username):
            return False
        adj_len = mi_offset - 20 + 24
        signed = msg[:2] + struct.pack("!H", adj_len) + msg[4:mi_offset]
        expected = hmac.new(key, signed, hashlib.sha1).digest()
        return hmac.compare_digest(attrs[ATTR_MESSAGE_INTEGRITY], expected)

    def _dispatch_packet(self, msg: bytes, ckey: str, send_back: Any) -> None:
        if len(msg) >= 4:
            first, mlen = struct.unpack_from("!HH", msg, 0)
            if 0x4000 <= first <= 0x7FFF:
                self._dispatch_channel(ckey, first, msg[4 : 4 + mlen])
                return
        try:
            msg_type, tx_id, attrs, mi_offset = _parse_stun_attrs(msg)
        except ValueError:
            return
        if msg_type == 0x0003:  # Allocate Request
            if self.refuse_allocate:
                with self._lock:
                    self.stats["refused_allocations"] += 1
                send_back(_stun_error(0x0113, tx_id, 403, "Allocation refused by test fault"))
                return
            if not self._auth_ok(msg, attrs, mi_offset):
                err = _stun_build(
                    0x0113,
                    tx_id,
                    [
                        (ATTR_ERROR_CODE, struct.pack("!BBBB", 0, 0, 4, 1) + b"Unauthorized"),
                        (ATTR_REALM, self.realm.encode("utf-8")),
                        (ATTR_NONCE, self._nonce.encode("utf-8")),
                    ],
                )
                send_back(err)
                return
            rs = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            rs.bind((self.host, 0))
            rport = rs.getsockname()[1]
            alloc = _TurnAlloc(rs, rport, send_back, expires_at=time.time() + self.lifetime_sec)
            with self._lock:
                old = self._allocs.get(ckey)
                self._allocs[ckey] = alloc
                self.stats["allocations"] += 1
            if old is not None:
                old.closed = True
                try:
                    old.relay_sock.close()
                except OSError:
                    pass
            threading.Thread(target=self._pump_relay, args=(ckey, alloc), daemon=True).start()
            resp = _stun_build(
                0x0103,
                tx_id,
                [
                    (ATTR_XOR_RELAYED_ADDRESS, _xor_addr(self.host, rport)),
                    (ATTR_XOR_MAPPED_ADDRESS, _xor_addr(self.host, rport)),
                    (ATTR_LIFETIME, struct.pack("!I", self.lifetime_sec)),
                ],
                integrity_key=self._key(),
            )
            send_back(resp)
        elif msg_type == 0x0004:  # Refresh Request
            if not self._auth_ok(msg, attrs, mi_offset):
                send_back(_stun_error(0x0114, tx_id, 401, "Unauthorized"))
                return
            life = struct.unpack("!I", attrs[ATTR_LIFETIME])[0] if ATTR_LIFETIME in attrs else self.lifetime_sec
            if life == 0:
                self._release(ckey)
            else:
                with self._lock:
                    if ckey in self._allocs:
                        self._allocs[ckey].expires_at = time.time() + life
                    self.stats["refreshes"] += 1
            send_back(_stun_build(0x0104, tx_id, [(ATTR_LIFETIME, struct.pack("!I", life))], integrity_key=self._key()))
        elif msg_type == 0x0008:  # CreatePermission
            if not self._auth_ok(msg, attrs, mi_offset):
                send_back(_stun_error(0x0118, tx_id, 401, "Unauthorized"))
                return
            peer = _decode_xor_addr(attrs.get(ATTR_XOR_PEER_ADDRESS, b""))
            with self._lock:
                alloc = self._allocs.get(ckey)
                if alloc and peer:
                    alloc.permissions.add(peer[0])
            send_back(_stun_build(0x0108, tx_id, [], integrity_key=self._key()))
        elif msg_type == 0x0009:  # ChannelBind
            if not self._auth_ok(msg, attrs, mi_offset):
                send_back(_stun_error(0x0119, tx_id, 401, "Unauthorized"))
                return
            peer = _decode_xor_addr(attrs.get(ATTR_XOR_PEER_ADDRESS, b""))
            ch_raw = attrs.get(ATTR_CHANNEL_NUMBER, b"")
            if peer and len(ch_raw) >= 2:
                ch = struct.unpack_from("!H", ch_raw, 0)[0]
                with self._lock:
                    alloc = self._allocs.get(ckey)
                    if alloc:
                        alloc.channels[ch] = peer
                        alloc.permissions.add(peer[0])
            send_back(_stun_build(0x0109, tx_id, [], integrity_key=self._key()))
        elif msg_type == 0x0016:  # Send Indication
            peer = _decode_xor_addr(attrs.get(ATTR_XOR_PEER_ADDRESS, b""))
            data = attrs.get(ATTR_DATA, b"")
            with self._lock:
                alloc = self._allocs.get(ckey)
            if alloc and peer and data:
                alloc.relay_sock.sendto(data, peer)
                with self._lock:
                    self.stats["relayed_tx_packets"] += 1


def _decode_xor_addr(val: bytes) -> tuple[str, int] | None:
    if len(val) < 8 or val[1] != 1:
        return None
    xport = struct.unpack_from("!H", val, 2)[0]
    port = xport ^ (STUN_MAGIC_INT >> 16)
    ip = socket.inet_ntop(socket.AF_INET, bytes(a ^ b for a, b in zip(val[4:8], STUN_MAGIC)))
    return ip, port


def _read_sip_frame(conn: socket.socket, buf: bytearray) -> bytes | None:
    while True:
        sep_idx = buf.find(b"\r\n\r\n")
        if sep_idx >= 0:
            hdr = bytes(buf[: sep_idx + 4])
            m = re.search(rb"(?im)^content-length:\s*(\d+)\s*$", hdr)
            clen = int(m.group(1)) if m else 0
            total = sep_idx + 4 + clen
            if len(buf) >= total:
                frame = bytes(buf[:total])
                del buf[:total]
                return frame
        chunk = conn.recv(4096)
        if not chunk:
            return None
        buf.extend(chunk)


def _aes_ctr(key: bytes, iv: bytes, data: bytes) -> bytes:
    """AES-128 counter mode through the system libcrypto (the standard library has no AES)."""
    global _LIBCRYPTO
    if _LIBCRYPTO is None:
        lib = ctypes.CDLL(ctypes.util.find_library("crypto") or "libcrypto.so.3")
        lib.EVP_CIPHER_CTX_new.restype = ctypes.c_void_p
        lib.EVP_CIPHER_CTX_free.argtypes = [ctypes.c_void_p]
        lib.EVP_aes_128_ctr.restype = ctypes.c_void_p
        lib.EVP_EncryptInit_ex.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p, ctypes.c_char_p, ctypes.c_char_p]
        lib.EVP_EncryptUpdate.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.POINTER(ctypes.c_int), ctypes.c_char_p, ctypes.c_int]
        _LIBCRYPTO = lib
    lib = _LIBCRYPTO
    ctx = lib.EVP_CIPHER_CTX_new()
    try:
        out = ctypes.create_string_buffer(len(data) + 16)
        n = ctypes.c_int(0)
        if lib.EVP_EncryptInit_ex(ctx, lib.EVP_aes_128_ctr(), None, key, iv) != 1 or \
                lib.EVP_EncryptUpdate(ctx, out, ctypes.byref(n), data, len(data)) != 1:
            raise RuntimeError("libcrypto AES-CTR failed")
        return out.raw[: n.value]
    finally:
        lib.EVP_CIPHER_CTX_free(ctx)


_LIBCRYPTO: Any = None

# RFC 4568 section 6.2: suite name -> length of the authentication tag in bytes.
SRTP_SUITES = {"AES_CM_128_HMAC_SHA1_80": 10, "AES_CM_128_HMAC_SHA1_32": 4}


def _rtp_header_len(pkt: bytes) -> int:
    """RFC 3550 section 5.1 fixed header + CSRC list + optional extension (5.3.1)."""
    if len(pkt) < 12 or pkt[0] >> 6 != 2:
        raise ValueError("not RTP version 2")
    n = 12 + 4 * (pkt[0] & 0x0F)
    if pkt[0] & 0x10:
        if len(pkt) < n + 4:
            raise ValueError("short RTP extension")
        n += 4 + 4 * struct.unpack_from("!H", pkt, n + 2)[0]
    if len(pkt) < n:
        raise ValueError("short RTP header")
    return n


class SrtpStream:
    """One direction of SRTP with the default transforms of RFC 3711 (one SSRC, no MKI)."""

    def __init__(self, master: bytes, tag_len: int) -> None:
        if len(master) != 30:
            raise ValueError("SDES key must be 16 bytes key + 14 bytes salt")
        self.master = master
        self.tag_len = tag_len
        # RFC 3711 section 4.3.1: "x = key_id XOR master_salt", key_id = <label> || r with r = 0.
        self._enc, self._auth, self._salt = (self._derive(label, n) for label, n in ((0, 16), (1, 20), (2, 14)))
        self._roc = 0
        self._last_seq: int | None = None

    def _derive(self, label: int, n: int) -> bytes:
        x = int.from_bytes(self.master[16:], "big") ^ (label << 48)
        return _aes_ctr(self.master[:16], (x << 16).to_bytes(16, "big"), b"\x00" * n)

    def _roc_for(self, seq: int) -> int:
        """RFC 3711 section 3.3.1 / appendix A: guess the rollover counter of this packet."""
        last = self._last_seq
        if last is None:
            return self._roc
        if last < 0x8000:
            return self._roc - 1 if seq - last > 0x8000 and self._roc else self._roc
        return self._roc + 1 if last - 0x8000 > seq else self._roc

    def _accept(self, seq: int, roc: int) -> None:
        if self._last_seq is None or (roc, seq) > (self._roc, self._last_seq):
            self._roc, self._last_seq = roc, seq

    def _crypt(self, pkt: bytes, hlen: int, roc: int) -> bytes:
        seq, ssrc = struct.unpack_from("!H", pkt, 2)[0], struct.unpack_from("!I", pkt, 8)[0]
        # RFC 3711 section 4.1.1: IV = (k_s * 2^16) XOR (SSRC * 2^64) XOR (i * 2^16)
        iv = (int.from_bytes(self._salt, "big") << 16) ^ (ssrc << 64) ^ (((roc << 16) | seq) << 16)
        return pkt[:hlen] + _aes_ctr(self._enc, iv.to_bytes(16, "big"), pkt[hlen:])

    def _tag(self, body: bytes, roc: int) -> bytes:
        # RFC 3711 section 4.2: M = Authenticated Portion || ROC
        return hmac.new(self._auth, body + struct.pack("!I", roc), hashlib.sha1).digest()[: self.tag_len]

    def protect(self, pkt: bytes) -> bytes:
        seq = struct.unpack_from("!H", pkt, 2)[0]
        roc = self._roc_for(seq)
        body = self._crypt(pkt, _rtp_header_len(pkt), roc)
        self._accept(seq, roc)
        return body + self._tag(body, roc)

    def unprotect(self, pkt: bytes) -> bytes | None:
        """Plain RTP, or None when the authentication tag is wrong."""
        body, tag = pkt[: -self.tag_len], pkt[-self.tag_len :]
        try:
            hlen = _rtp_header_len(body)
        except ValueError:
            return None
        seq = struct.unpack_from("!H", body, 2)[0]
        roc = self._roc_for(seq)
        if not hmac.compare_digest(tag, self._tag(body, roc)):
            return None
        self._accept(seq, roc)
        return self._crypt(body, hlen, roc)


@dataclass
class _EchoCall:
    """Accepted audio of one Call-ID."""

    echo: bool  # False while the offer is on hold or does not want to receive
    srtp: _EchoSrtp | None = None


@dataclass
class _EchoSrtp:
    suite: str
    rx: SrtpStream  # keyed by the offer
    tx: SrtpStream  # keyed by our answer
    ssrc: int = field(default_factory=lambda: secrets.randbits(32))


class SyntheticSipEchoServer:
    """Framed SIP/TLS (or TCP) registrar + INVITE/re-INVITE + UDP RTP echo server."""

    def __init__(self, host: str = "127.0.0.1", port: int = 0, *, tls_context: ssl.SSLContext | None = None) -> None:
        self.host = host
        self.tls_context = tls_context
        self._sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._sock.settimeout(0.2)
        self._sock.bind((host, port))
        self._sock.listen(32)
        self.port = self._sock.getsockname()[1]
        self._rtp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self._rtp.settimeout(0.2)
        self._rtp.bind((host, 0))
        self.rtp_port = self._rtp.getsockname()[1]
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self.stats = {"registers": 0, "invites": 0, "reinvites": 0, "byes": 0, "rtp_rx_packets": 0, "rtp_tx_packets": 0,
                      "srtp_calls": 0, "srtp_auth_fail": 0, "rtp_invalid": 0, "rtcp_ignored": 0, "rtp_rx_peak": 0}
        self._calls: dict[str, _EchoCall] = {}
        self._seen_calls: set[str] = set()
        self._srtp_calls: set[str] = set()
        self._t_sip = threading.Thread(target=self._serve_sip, daemon=True)
        self._t_rtp = threading.Thread(target=self._serve_rtp, daemon=True)

    def start(self) -> "SyntheticSipEchoServer":
        self._t_sip.start()
        self._t_rtp.start()
        return self

    def stop(self) -> None:
        self._stop.set()
        for s in (self._sock, self._rtp):
            try:
                s.close()
            except OSError:
                pass
        self._t_sip.join(timeout=2)
        self._t_rtp.join(timeout=2)

    def _serve_rtp(self) -> None:
        while not self._stop.is_set():
            try:
                data, peer = self._rtp.recvfrom(4096)
            except socket.timeout:
                continue
            except OSError:
                break
            out = self._echo_packet(data)
            if out is None:
                continue
            with self._lock:  # count before sending: the receiver may read the counters at once
                self.stats["rtp_tx_packets"] += 1
            try:
                self._rtp.sendto(out, peer)
            except OSError:
                pass

    def _echo_packet(self, data: bytes) -> bytes | None:
        """Echo of one packet; with SRTP calls up, only a packet that authenticates is answered."""
        # RFC 5761 section 4: RTCP packet types 192-223 share the port when RTP and RTCP are multiplexed.
        if len(data) >= 2 and 192 <= data[1] <= 223:
            with self._lock:
                self.stats["rtcp_ignored"] += 1
            return None
        with self._lock:
            try:
                _rtp_header_len(data)
            except ValueError:
                self.stats["rtp_invalid"] += 1
                return None
            secured = [(c, c.srtp) for c in self._calls.values() if c.srtp is not None]
            for call, srtp in secured:
                plain = srtp.rx.unprotect(data)
                if plain is None:
                    continue
                self._count_rx(plain)
                if not call.echo:
                    return None
                return srtp.tx.protect(plain[:8] + struct.pack("!I", srtp.ssrc) + plain[12:])
            if secured:
                self.stats["srtp_auth_fail"] += 1
                return None
            if not self._calls:  # late packets after BYE are not media of a call
                self.stats["rtp_invalid"] += 1
                return None
            self._count_rx(data)
            # Plain packets do not say which call they belong to: with one call on hold, echo none.
            return data if all(c.echo for c in self._calls.values()) else None

    def _count_rx(self, plain: bytes) -> None:
        self.stats["rtp_rx_packets"] += 1
        if plain[1] & 0x7F == 0:  # PCMU: remember the loudest sample seen
            peak = max((_ulaw_abs(b) for b in plain[_rtp_header_len(plain):]), default=0)
            self.stats["rtp_rx_peak"] = max(self.stats["rtp_rx_peak"], peak)

    def _answer_sdp(self, cid: str, offer: str) -> str | None:
        """SDP answer for the offer (RFC 3264); None when it cannot be answered. Caller holds the lock.

        A refused re-INVITE leaves the call as it was (RFC 3261 section 14.1).
        """
        head = f"v=0\r\no=- 1 1 IN IP4 {self.host}\r\ns=echo\r\nc=IN IP4 {self.host}\r\nt=0 0\r\n"
        parts = re.split(r"(?m)^(?=m=)", offer.replace("\r\n", "\n"))
        if offer.strip() and len(parts) == 1:
            return None  # a body without any stream is no offer
        old = self._calls.get(cid)
        out, call = "", None
        for sec in parts[1:]:
            fields = sec.split("\n", 1)[0][2:].split()
            if len(fields) < 4:
                return None
            kind, port, proto, *pts = fields
            if kind != "audio" or call is not None or port == "0":
                # RFC 3264 section 6: a refused stream keeps its m= line, with port zero.
                out += f"m={kind} 0 {proto} {' '.join(pts)}\r\n"
                continue
            # RFC 3264 section 6.1: sendonly is answered with recvonly and the reverse, inactive with inactive.
            # The attribute of the stream overrides the one of the session (RFC 4566 section 6).
            wish = next((m.group(1) for m in (re.search(r"(?m)^a=(sendrecv|sendonly|recvonly|inactive)\s*$", x)
                                              for x in (sec, parts[0])) if m), "sendrecv")
            direction = {"sendonly": "recvonly", "recvonly": "sendonly"}.get(wish, wish)
            call = _EchoCall(echo=wish == "sendrecv")
            pt = "0" if "0" in pts else pts[0]
            rtpmap = re.search(rf"(?m)^a=rtpmap:{re.escape(pt)} .+$", sec)
            out += f"m=audio {self.rtp_port} {proto} {pt}\r\n"
            out += (rtpmap.group(0).strip() if rtpmap else "a=rtpmap:0 PCMU/8000") + "\r\n"
            for tag, suite, key in re.findall(r"(?m)^a=crypto:(\d+) (\S+) inline:([A-Za-z0-9+/=]+)", sec):
                try:
                    offered = base64.b64decode(key, validate=True)
                    if suite not in SRTP_SUITES or len(offered) != 30:
                        continue
                except ValueError:
                    continue  # an unusable key: try the next crypto line
                if old and old.srtp and old.srtp.rx.master == offered and old.srtp.suite == suite:
                    call.srtp = old.srtp  # same key: the packet counters go on
                else:
                    n = SRTP_SUITES[suite]
                    call.srtp = _EchoSrtp(suite, SrtpStream(offered, n), SrtpStream(secrets.token_bytes(30), n))
                # RFC 4568 section 5.1.2: the answer repeats the accepted tag and suite with our own key.
                out += f"a=crypto:{tag} {suite} inline:{base64.b64encode(call.srtp.tx.master).decode()}\r\n"
                break
            if call.srtp is None and "SAVP" in proto:
                return None
            out += f"a={direction}\r\n"
        if len(parts) == 1:  # INVITE without an offer: the 200 carries ours
            call = _EchoCall(echo=True)
            out = f"m=audio {self.rtp_port} RTP/AVP 0\r\na=rtpmap:0 PCMU/8000\r\na=sendrecv\r\n"
        if call is None:
            self._calls.pop(cid, None)
        else:
            self._calls[cid] = call
            if call.srtp and cid not in self._srtp_calls:
                self._srtp_calls.add(cid)
                self.stats["srtp_calls"] += 1
        return head + out

    def _serve_sip(self) -> None:
        while not self._stop.is_set():
            try:
                raw, _addr = self._sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=self._handle_sip, args=(raw,), daemon=True).start()

    def _handle_sip(self, raw: socket.socket) -> None:
        conn: socket.socket = raw
        try:
            if self.tls_context is not None:
                conn = self.tls_context.wrap_socket(raw, server_side=True)
            buf = bytearray()
            while not self._stop.is_set():
                frame = _read_sip_frame(conn, buf)
                if frame is None:
                    break
                text = frame.decode("utf-8", "replace")
                method = text.split(" ", 1)[0]
                via = re.findall(r"(?im)^Via:[^\r\n]+", text)
                from_h = re.search(r"(?im)^From:[^\r\n]+", text)
                to_h = re.search(r"(?im)^To:[^\r\n]+", text)
                cid_h = re.search(r"(?im)^Call-ID:\s*([^\r\n]+)", text)
                cseq_h = re.search(r"(?im)^CSeq:[^\r\n]+", text)
                cid = cid_h.group(1).strip() if cid_h else "none"
                body, status = "", "200 OK"
                if method == "REGISTER":
                    with self._lock:
                        self.stats["registers"] += 1
                elif method == "INVITE":
                    with self._lock:
                        if cid in self._seen_calls:
                            self.stats["reinvites"] += 1
                        else:
                            self._seen_calls.add(cid)
                            self.stats["invites"] += 1
                        answer = self._answer_sdp(cid, text.partition("\r\n\r\n")[2])
                    if answer is None:
                        status = "488 Not Acceptable Here"
                    else:
                        body = answer
                elif method == "BYE":
                    with self._lock:
                        self.stats["byes"] += 1
                        self._calls.pop(cid, None)
                elif method == "ACK":
                    continue
                hdrs = [f"SIP/2.0 {status}", *via]
                if from_h:
                    hdrs.append(from_h.group(0))
                if to_h:
                    to_val = to_h.group(0)
                    if ";tag=" not in to_val.lower():
                        to_val += ";tag=es-echo"
                    hdrs.append(to_val)
                if cid_h:
                    hdrs.append(f"Call-ID: {cid}")
                if cseq_h:
                    hdrs.append(cseq_h.group(0))
                if method == "REGISTER":
                    # RFC 3261 section 10.3 step 8: the 200 lists the current bindings.
                    hdrs += [h.strip() for h in re.findall(r"(?im)^(?:Contact|Expires):[^\r\n]+", text)]
                elif method == "INVITE" and body:
                    # RFC 3261 section 12.1.1: a 2xx that creates a dialog MUST carry a Contact.
                    proto = "tls" if self.tls_context is not None else "tcp"
                    hdrs.append(f"Contact: <sip:echo@{self.host}:{self.port};transport={proto}>")
                    hdrs.append("Content-Type: application/sdp")
                hdrs.append(f"Content-Length: {len(body.encode('utf-8'))}")
                conn.sendall(("\r\n".join(hdrs) + "\r\n\r\n" + body).encode("utf-8"))
        except (OSError, ssl.SSLError):
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass


def _ulaw_abs(b: int) -> int:
    """Absolute linear value of one G.711 mu-law byte."""
    b = ~b & 0xFF
    return ((((b & 0x0F) << 3) + 0x84) << ((b >> 4) & 7)) - 0x84


class CaptivePortalServer:
    """Minimal HTTP server returning 302 redirect on Android connectivity probes."""

    def __init__(self, host: str = "127.0.0.1", port: int = 0) -> None:
        self.host = host
        self._sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._sock.settimeout(0.2)
        self._sock.bind((host, port))
        self._sock.listen(16)
        self.port = self._sock.getsockname()[1]
        self._stop = threading.Event()
        self.hits = 0
        self._thread = threading.Thread(target=self._serve, daemon=True)

    def start(self) -> "CaptivePortalServer":
        self._thread.start()
        return self

    def stop(self) -> None:
        self._stop.set()
        try:
            self._sock.close()
        except OSError:
            pass
        self._thread.join(timeout=2)

    def _serve(self) -> None:
        while not self._stop.is_set():
            try:
                conn, _ = self._sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                req = conn.recv(4096).decode("utf-8", "replace")
                self.hits += 1
                if "/portal" in req.split("\r\n", 1)[0]:
                    body = b"<html><body>Sign in required (synthetic captive portal)</body></html>"
                    resp = (
                        b"HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n"
                        + f"Content-Length: {len(body)}\r\nConnection: close\r\n\r\n".encode()
                        + body
                    )
                else:
                    loc = f"http://{self.host}:{self.port}/portal"
                    resp = (
                        f"HTTP/1.1 302 Found\r\nLocation: {loc}\r\n"
                        "Content-Length: 0\r\nConnection: close\r\n\r\n"
                    ).encode("utf-8")
                conn.sendall(resp)
            except OSError:
                pass
            finally:
                conn.close()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run synthetic SOCKS5/TURN/SIP-echo/portal peers.")
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--state-dir", required=True)
    parser.add_argument("--socks-fault", default="normal", choices=("normal", "auth_fail", "connect_refuse"))
    parser.add_argument("--turn-refuse", action="store_true")
    parser.add_argument("--turn-transport", default="tcp", choices=("tcp", "udp"))
    parser.add_argument("--socks-user", default="matrix-user")
    parser.add_argument("--socks-pass-env", default="ES_SYNTH_SOCKS_PASS")
    args = parser.parse_args(argv)

    import os
    state = Path(args.state_dir)
    state.mkdir(parents=True, exist_ok=True)
    pw = os.environ.get(args.socks_pass_env) or secrets.token_hex(12)
    certs = generate_synthetic_ca(state / "certs", san_hosts=[args.bind, "127.0.0.1", "localhost"])
    tls_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls_ctx.load_cert_chain(str(certs["server_cert"]), str(certs["server_key"]))

    socks = Socks5Server(args.bind, 0, username=args.socks_user, password=pw, tls_context=tls_ctx, fault=args.socks_fault).start()
    turn = TurnServer(
        args.bind, 0, transport=args.turn_transport,
        tls_context=tls_ctx if args.turn_transport == "tcp" else None,
        username=args.socks_user, password=pw, refuse_allocate=args.turn_refuse,
    ).start()
    sip = SyntheticSipEchoServer(args.bind, 0, tls_context=tls_ctx).start()
    portal = CaptivePortalServer(args.bind, 0).start()

    info = {
        "bind": args.bind,
        "ca_cert": str(certs["ca_cert"]),
        "socks_port": socks.port,
        "turn_port": turn.port,
        "turn_transport": args.turn_transport,
        "sip_port": sip.port,
        "sip_rtp_port": sip.rtp_port,
        "portal_port": portal.port,
    }
    (state / "peers.json").write_text(json.dumps(info, indent=2), encoding="utf-8")
    print(json.dumps(info), flush=True)
    try:
        while True:
            time.sleep(1.0)
            # Faults from outside: "touch STATE_DIR/kill-socks" drops every proxied connection once;
            # while STATE_DIR/turn-refuse exists, TURN Allocate is refused.
            if (state / "kill-socks").exists():
                (state / "kill-socks").unlink()
                socks.kill_active()
            turn.refuse_allocate = args.turn_refuse or (state / "turn-refuse").exists()
            (state / "stats.json").write_text(
                json.dumps({"socks_events": socks.events[-50:], "turn": turn.stats, "sip": sip.stats, "portal_hits": portal.hits}, indent=2),
                encoding="utf-8",
            )
    except KeyboardInterrupt:
        return 0
    finally:
        for srv in (socks, turn, sip, portal):
            srv.stop()


if __name__ == "__main__":
    raise SystemExit(main())
