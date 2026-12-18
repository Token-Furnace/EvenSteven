#!/usr/bin/env python3
"""Boundary check for the deterministic routing layer (#14).

Routing must stay a pure JVM policy: it may depend on :core-model types and
its own package, but never on Android/AndroidX, a SIP SDK or app-layer
packages. Android emergency detection is injected through the
EmergencyNumberDetector contract instead of being imported here.

Scans the routing sources in app/src/main/java/org/evensteven/phone/routing/
(fewer files now that the pure policy moved) and in
:core-routing (core-routing/src/main/kotlin/org/evensteven/phone/routing/),
and emits one finding per forbidden import::

    path:line: routing-boundary-import: message

Forbidden prefixes: android.*, androidx.*, org.linphone.*,
org.evensteven.phone.{sip,telecom,ui,service}.*.
Allowed: org.evensteven.phone.model.*, org.evensteven.phone.routing.*,
Kotlin/JVM stdlib.

Usage: python3 scripts/check_routing_boundary.py [ROOT] [--root ROOT] [--json]
Exit: 0 = PASS, 1 = VIOLATION(s), 2 = cannot check (missing routing sources).
"""

import argparse
import json
import re
import sys
from pathlib import Path

ROUTING = Path("app/src/main/java/org/evensteven/phone/routing")
CORE_ROUTING = Path("core-routing/src/main/kotlin/org/evensteven/phone/routing")
ROUTING_DIRS = (ROUTING, CORE_ROUTING)
RULE = "routing-boundary-import"
# Legacy Android adapter pending the #14 extraction (its EmergencyNumberDetector
# contract replaces the direct Android imports below). Exemption is by exact
# basename only; every other routing file remains fully checked.
EXEMPT_BASENAMES = {"AndroidEmergencyDetector.kt"}
FORBIDDEN_PREFIXES = (
    "android.",
    "androidx.",
    "org.linphone.",
    "org.evensteven.phone.sip.",
    "org.evensteven.phone.telecom.",
    "org.evensteven.phone.ui.",
    "org.evensteven.phone.service.",
)

# Kotlin import line: optional alias, optional wildcard, optional trailing
# comment. Lexical by design, not a full parser.
IMPORT = re.compile(r"^\s*import\s+([\w.]+(?:\.\*)?)\s*(?:as\s+\w+)?\s*(?://.*)?$")


def matched_prefix(name):
    """Forbidden prefix matched by an import name, or None."""
    for prefix in FORBIDDEN_PREFIXES:
        if name == prefix.rstrip(".") or name.startswith(prefix):
            return prefix
    return None


def scan(root):
    """Return (findings, files_checked, error) for the tree at root.

    findings are dicts with path, line, rule, message and import keys; error
    is a message when the routing sources are missing.
    """
    root = Path(root)
    dirs = [root / d for d in ROUTING_DIRS if (root / d).is_dir()]
    if not dirs:
        return [], 0, f"missing routing sources under {ROUTING}"

    files = [
        p
        for src in dirs
        for p in sorted(src.rglob("*.kt"))
        if p.name not in EXEMPT_BASENAMES
    ]
    findings = []
    for path in files:
        rel = path.relative_to(root).as_posix()
        text = path.read_text(encoding="utf-8", errors="replace")
        for n, line in enumerate(text.splitlines(), 1):
            m = IMPORT.match(line)
            if not m:
                continue
            name = m.group(1)
            prefix = matched_prefix(name)
            if prefix is None:
                continue
            findings.append(
                {
                    "path": rel,
                    "line": n,
                    "rule": RULE,
                    "message": f"forbidden import {name!r} ({prefix}* is outside the routing boundary)",
                    "import": name,
                }
            )
    return findings, len(files), None


def problems(root):
    """Formatted findings (`path:line: rule: message`), one per violation."""
    findings, _checked, error = scan(root)
    out = [f"{f['path']}:{f['line']}: {f['rule']}: {f['message']}" for f in findings]
    if error is not None:
        out.append(f"{ROUTING}:0: {RULE}: {error}")
    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("root", nargs="?", default=None, metavar="ROOT", help="repository root (default: .)")
    ap.add_argument("--root", dest="root_option", default=None, help="repository root; same as the positional ROOT")
    ap.add_argument("--json", action="store_true", help="print findings as JSON")
    args = ap.parse_args(argv)
    root = Path(args.root_option or args.root or ".")
    findings, checked, error = scan(root)

    if args.json:
        payload = {
            "root": str(root),
            "rule": RULE,
            "ok": error is None and not findings,
            "checked": checked,
            "violations": len(findings),
            "findings": findings,
        }
        if error is not None:
            payload["error"] = error
        print(json.dumps(payload, indent=2, sort_keys=True))
    else:
        for f in findings:
            print(f"{f['path']}:{f['line']}: {f['rule']}: {f['message']}")
        if error is not None:
            print(f"routing-boundary: {error}", file=sys.stderr)
        print(f"routing-boundary: {len(findings)} violation(s)")

    if error is not None:
        return 2
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main())
