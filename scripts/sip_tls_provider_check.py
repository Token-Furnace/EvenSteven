#!/usr/bin/env python3
"""Multi-provider SIP-over-TLS trust check (release gate).

Completes a TLS handshake with every endpoint in scripts/sip-tls-endpoints.json and
verifies the server chain and hostname using ONLY the roots the app ships
(app/src/main/assets/ca/mozilla-cacert.pem + supplement.pem; the Android system
store, which the app also adds on the phone, is deliberately left out so a gap in
our bundle cannot hide behind the CI host's store).

It approximates the engines' verification: Linphone/belle-sip uses mbedTLS and
baresip uses OpenSSL with this same root list (SipTrustStore writes it to
<filesDir>/sip-trust/roots.pem). Python's ssl module is OpenSSL with
CERT_REQUIRED, hostname checking and SNI.

Result per endpoint:
  OK    chain and hostname verified
  WARN  network problem (DNS, refused, timeout, handshake I/O) - not a trust failure
  ERROR certificate verification failed (unknown CA, expired, hostname mismatch)

Exit codes: 0 no ERROR (warnings allowed), 1 at least one ERROR,
            2 every endpoint WARN (no evidence at all; treat as not run).

Usage: python3 -I scripts/sip_tls_provider_check.py [--endpoints FILE] [--timeout S] [--only SUBSTR]
"""
import argparse
import concurrent.futures as cf
import json
import os
import socket
import ssl
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(ROOT, "app", "src", "main", "assets", "ca")
BUNDLE_FILES = ("mozilla-cacert.pem", "supplement.pem")


def make_context():
    fd, path = tempfile.mkstemp(suffix=".pem")
    with os.fdopen(fd, "wb") as out:
        for f in BUNDLE_FILES:
            out.write(open(os.path.join(ASSETS, f), "rb").read())
            out.write(b"\n")
    try:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)  # CERT_REQUIRED + check_hostname
        ctx.load_verify_locations(cafile=path)  # our roots only, no default store
    finally:
        os.unlink(path)
    return ctx


def probe(ctx, ep, timeout):
    host, port = ep["host"], int(ep.get("port", 5061))
    try:
        sock = socket.create_connection((host, port), timeout=timeout)
    except OSError as e:
        return "WARN", "connect: %s" % e
    try:
        with ctx.wrap_socket(sock, server_hostname=host) as tls:
            cert = tls.getpeercert()
            issuer = dict(x[0] for x in cert.get("issuer", ())).get("commonName", "?")
            return "OK", "%s, issuer %s, expires %s" % (tls.version(), issuer, cert.get("notAfter"))
    except ssl.SSLCertVerificationError as e:
        return "ERROR", "certificate verification failed: %s" % (e.verify_message or e)
    except (ssl.SSLError, OSError) as e:
        return "WARN", "handshake: %s" % e
    finally:
        sock.close()


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--endpoints", default=os.path.join(ROOT, "scripts", "sip-tls-endpoints.json"))
    ap.add_argument("--timeout", type=float, default=8.0)
    ap.add_argument("--only", help="only endpoints whose provider or host contains this text")
    a = ap.parse_args()
    eps = json.load(open(a.endpoints))["endpoints"]
    if a.only:
        eps = [e for e in eps if a.only in e["host"] or a.only in e["provider"]]
    ctx = make_context()
    with cf.ThreadPoolExecutor(16) as ex:
        results = list(ex.map(lambda e: (e, probe(ctx, e, a.timeout)), eps))
    counts = {"OK": 0, "WARN": 0, "ERROR": 0}
    for ep, (status, detail) in results:
        counts[status] += 1
        print("%-5s %-22s %s:%s  %s" % (status, ep["provider"], ep["host"], ep.get("port", 5061), detail))
    print("summary: %d OK, %d WARN (network), %d ERROR (trust)" % (counts["OK"], counts["WARN"], counts["ERROR"]))
    if counts["ERROR"]:
        return 1
    if counts["OK"] == 0:
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
