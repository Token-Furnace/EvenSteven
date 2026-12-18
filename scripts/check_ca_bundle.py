#!/usr/bin/env python3
"""Freshness gate for the SIP TLS root bundle (app/src/main/assets/ca/).

Offline (every PR / build):
  * mozilla-cacert.pem and supplement.pem match the sha256 in BUNDLE-INFO.json;
  * the Mozilla snapshot (mozilla_as_of) is not older than max_age_days (90);
  * every supplement root parses, matches its pinned fingerprint and is not expired.
--online (scheduled and release jobs) also:
  * the pinned Mozilla sha256 equals the latest https://curl.se/ca/cacert.pem.sha256.

Fix any failure with:  python3 -I scripts/update-ca-bundle.py

Exit codes: 0 ok, 1 check failed, 3 --online could not reach curl.se (network).
Needs the openssl CLI.
"""
import argparse
import datetime as dt
import hashlib
import json
import os
import re
import subprocess
import sys
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(ROOT, "app", "src", "main", "assets", "ca")
PEM_RE = re.compile(rb"-----BEGIN CERTIFICATE-----.+?-----END CERTIFICATE-----", re.S)
FIX = "run: python3 -I scripts/update-ca-bundle.py"


def openssl(args, data):
    p = subprocess.run(["openssl"] + args, input=data, capture_output=True)
    if p.returncode != 0:
        raise ValueError(p.stderr.decode(errors="replace").strip())
    return p.stdout.decode()


def check(assets, now, online):
    errors = []
    info = json.load(open(os.path.join(assets, "BUNDLE-INFO.json")))
    for key in ("mozilla", "supplement"):
        part = info[key]
        data = open(os.path.join(assets, part["file"]), "rb").read()
        if hashlib.sha256(data).hexdigest() != part["sha256"]:
            errors.append("%s sha256 does not match BUNDLE-INFO.json (%s)" % (part["file"], FIX))
    moz = open(os.path.join(assets, info["mozilla"]["file"]), "rb").read()
    n = len(PEM_RE.findall(moz))
    if n != info["mozilla"]["certificates"] or n < 100:
        errors.append("mozilla bundle has %d certificates (info says %d)" % (n, info["mozilla"]["certificates"]))
    as_of = dt.datetime.strptime(info["mozilla"]["mozilla_as_of"], "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=dt.timezone.utc)
    age = (now - as_of).days
    max_age = int(info.get("max_age_days", 90))
    if age > max_age:
        errors.append("Mozilla root snapshot is %d days old (max %d) (%s)" % (age, max_age, FIX))
    sup = open(os.path.join(assets, info["supplement"]["file"]), "rb").read()
    blocks = PEM_RE.findall(sup)
    pinned = {r["sha256_fingerprint"]: r["name"] for r in info["supplement"]["roots"]}
    if len(blocks) != len(pinned):
        errors.append("supplement has %d certificates, BUNDLE-INFO lists %d" % (len(blocks), len(pinned)))
    for b in blocks:
        try:
            fp = openssl(["x509", "-noout", "-fingerprint", "-sha256"], b).strip().split("=", 1)[1]
            end = openssl(["x509", "-noout", "-enddate"], b).strip().split("=", 1)[1]
        except ValueError as e:
            errors.append("supplement certificate does not parse: %s" % e)
            continue
        if fp not in pinned:
            errors.append("supplement root %s is not pinned in BUNDLE-INFO.json" % fp)
        exp = dt.datetime.strptime(end.replace(" GMT", ""), "%b %d %H:%M:%S %Y").replace(tzinfo=dt.timezone.utc)
        if exp <= now:
            errors.append("supplement root %s expired %s" % (pinned.get(fp, fp), end))
    print("offline: mozilla %d roots, as of %s (%d days, max %d); supplement %d roots"
          % (n, info["mozilla"]["mozilla_as_of"], age, max_age, len(blocks)))
    if online:
        try:
            req = urllib.request.Request("https://curl.se/ca/cacert.pem.sha256",
                                         headers={"User-Agent": "evensteven-ca-check"})
            latest = urllib.request.urlopen(req, timeout=30).read().split()[0].decode()
        except OSError as e:
            print("WARN: cannot reach curl.se: %s" % e)
            return errors, 3
        if latest != info["mozilla"]["sha256"]:
            errors.append("bundled Mozilla roots differ from the latest curl.se cacert.pem (%s)" % FIX)
        else:
            print("online: pinned Mozilla bundle is the latest published")
    return errors, 0


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--online", action="store_true", help="also compare with the latest curl.se bundle")
    ap.add_argument("--assets", default=ASSETS, help=argparse.SUPPRESS)
    ap.add_argument("--now", help=argparse.SUPPRESS)  # testing: ISO date
    a = ap.parse_args()
    now = (dt.datetime.strptime(a.now, "%Y-%m-%d").replace(tzinfo=dt.timezone.utc) if a.now
           else dt.datetime.now(dt.timezone.utc))
    errors, net = check(a.assets, now, a.online)
    for e in errors:
        print("ERROR:", e)
    if errors:
        return 1
    return net


if __name__ == "__main__":
    sys.exit(main())
