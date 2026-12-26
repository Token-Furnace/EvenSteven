#!/usr/bin/env python3
"""#489 signing known-answer test for the Python side (scripts/es-remote).

Normative format (arch-core decision 2026-12-18): the #496 guard's
RemoteControlEnvelope.canonicalSigningPayload() — BE32 field count (7),
then per field BE32 byte-length + UTF-8 bytes:
[requestId, timestampMs, nonce, keyId, action, targetNumber|"", payload].
Signature: Ed25519 (RFC 8032), standard base64.

Vectors live in feature-remotecontrol/src/test/resources/remotecontrol/kat-vectors.json
and are consumed identically by the Kotlin guard test
(RemoteControlKatTest). This verifier is pure stdlib (RFC 8032 ref math)
so CI needs no third-party crypto package. Test key is RFC 8032 TEST 1
seed — TEST ONLY, never enroll on a device.
"""

import base64
import hashlib
import json
import struct
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
VECTORS = ROOT / "feature-remotecontrol/src/test/resources/remotecontrol/kat-vectors.json"

# --- minimal RFC 8032 verify (ref math, hashlib only) ---
_q = 2**255 - 19
_l = 2**252 + 27742317777372353535851937790883648493


def _inv(x):
    return pow(x, _q - 2, _q)


_d = -121665 * _inv(121666) % _q
_I = pow(2, (_q - 1) // 4, _q)


def _bit(h, i):
    return (h[i // 8] >> (i % 8)) & 1


def _xrecover(y):
    xx = (y * y - 1) * _inv(_d * y * y + 1)
    x = pow(xx, (_q + 3) // 8, _q)
    if (x * x - xx) % _q != 0:
        x = (x * _I) % _q
    if x % 2 != 0:
        x = _q - x
    return x


_By = 4 * _inv(5) % _q
_B = [_xrecover(_By) % _q, _By % _q]


def _edwards(P, Q):
    x1, y1 = P
    x2, y2 = Q
    den = _inv(1 + _d * x1 * x2 * y1 * y2)
    x3 = (x1 * y2 + x2 * y1) * den % _q
    y3 = (y1 * y2 + x1 * x2) * _inv(1 - _d * x1 * x2 * y1 * y2) % _q
    return [x3, y3]


def _scalarmult(P, e):
    if e == 0:
        return [0, 1]
    Q = _scalarmult(P, e // 2)
    Q = _edwards(Q, Q)
    if e & 1:
        Q = _edwards(Q, P)
    return Q


def _encodepoint(P):
    x, y = P
    bits = [(y >> i) & 1 for i in range(255)] + [x & 1]
    return bytes(sum(bits[i * 8 + j] << j for j in range(8)) for i in range(32))


def _decodeint(s):
    return sum(2**i * _bit(s, i) for i in range(256))


def _decodepoint(s):
    y = sum(2**i * _bit(s, i) for i in range(255))
    x = _xrecover(y)
    if x & 1 != _bit(s, 255):
        x = _q - x
    P = [x, y]
    xx, yy = P
    if (-xx * xx + yy * yy - 1 - _d * xx * xx * yy * yy) % _q != 0:
        raise ValueError("point not on curve")
    return P


def _hint(m):
    h = hashlib.sha512(m).digest()
    return sum(2**i * _bit(h, i) for i in range(512))


def ed25519_verify(sig: bytes, msg: bytes, pk: bytes) -> bool:
    if len(sig) != 64 or len(pk) != 32:
        return False
    try:
        R = _decodepoint(sig[:32])
        A = _decodepoint(pk)
    except Exception:
        return False
    S = _decodeint(sig[32:])
    if S >= _l:
        return False
    h = _hint(sig[:32] + pk + msg)
    return _scalarmult(_B, S) == _edwards(R, _scalarmult(A, h))


def canonical_bytes(vec) -> bytes:
    fields = [
        vec["requestId"],
        str(vec["timestampMs"]),
        vec["nonce"],
        vec["keyId"],
        vec["action"],
        vec["targetNumber"] or "",
        vec["payloadCanonicalJson"],
    ]
    out = struct.pack(">I", len(fields))
    for f in fields:
        data = f.encode("utf-8")
        out += struct.pack(">I", len(data)) + data
    return out


class RemoteKatTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.doc = json.loads(VECTORS.read_text(encoding="utf-8"))
        cls.pk = bytes.fromhex(cls.doc["testKey"]["publicKeyRawHex"])

    def test_rfc8032_sanity(self):
        sig = bytes.fromhex(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155"
            "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
        )
        self.assertTrue(ed25519_verify(sig, b"", self.pk))

    def test_vectors_match_canonical_and_verify(self):
        vectors = self.doc["vectors"]
        self.assertEqual(4, len(vectors))
        for vec in vectors:
            with self.subTest(requestId=vec["requestId"]):
                raw = canonical_bytes(vec)
                self.assertEqual(vec["canonicalPayloadHex"], raw.hex())
                sig = base64.b64decode(vec["signatureBase64"])
                self.assertEqual(vec["expectedValid"], ed25519_verify(sig, raw, self.pk))

    def test_decision_recorded_in_vector_file(self):
        self.assertIn("NORMATIVE", self.doc["decision"])
        self.assertIn("canonicalSigningPayload", self.doc["format"])


if __name__ == "__main__":
    unittest.main()
