#!/usr/bin/env python3
"""CI cover for the lab-proof SIP registrar (scripts/lab-proof/sip_lab_registrar.py).

The registrar is the incoming-call source of the #844 ring proof. Its protocol
logic is exercised here over a loopback socket with a fake SIP client, so the
proof harness is checked without an emulator.
"""

import importlib.util
import pathlib
import unittest

MODULE = pathlib.Path(__file__).resolve().parent / "lab-proof" / "sip_lab_registrar.py"


def load():
    spec = importlib.util.spec_from_file_location("sip_lab_registrar", MODULE)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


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


if __name__ == "__main__":
    unittest.main()
