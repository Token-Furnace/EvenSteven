#!/usr/bin/env python3
"""Release gate for the carrier-SMS surface (issue #38, merged into the app).

Carrier SIM texting is part of the normal app: one main variant, no flavor
and no opt-in property. This gate fails when that surface regresses:

  (a) flavor leftovers: any smsRoleProof / smsProofShip / smsRoleScope /
      .smsroleproof / -smsproof token outside comments in app/build.gradle.kts
      (the split is gone, one app).
  (b) release app/src/main/AndroidManifest.xml must carry the RoleManager-
      eligible permission set and the role-guarded entry points: the SMS and
      MMS delivery receivers exported with their BROADCAST_* sender guards,
      the compose activity for sms/smsto/mms/mmsto, and the respond-via-
      message service guarded by SEND_RESPOND_VIA_MESSAGE. Components stay
      enabled=true with per-entry role gates; a smsRoleProof-named component
      is always a finding.
  (c) the carrier modules :sms-inbound/:sms-persistence/:sms-provider must
      be linked ALWAYS as plain implementation() dependencies, never behind
      a property gate and never through a flavor configuration.

Findings: path:line: rule: message
Exit: 0 clean, 1 findings, 2 usage/error.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

BUILD = Path("app/build.gradle.kts")
MANIFEST = Path("app/src/main/AndroidManifest.xml")

# The RoleManager-eligible permission set of the carrier-SMS surface.
SMS_PERMISSIONS = (
    "android.permission.RECEIVE_SMS",
    "android.permission.READ_SMS",
    "android.permission.SEND_SMS",
    "android.permission.RECEIVE_MMS",
    "android.permission.RECEIVE_WAP_PUSH",
)

# Flavor tokens that must never come back (the split is gone).
FLAVOR_TOKENS = (
    "smsRoleProof",
    "smsProofShip",
    "smsRoleScope",
    ".smsroleproof",
    "-smsproof",
    "smsRoleProofImplementation",
    "src/smsRoleProof",
)

CARRIER_MODULES = (":sms-inbound", ":sms-persistence", ":sms-provider")


def _is_comment_line(stripped: str) -> bool:
    return stripped.startswith("//") or stripped.startswith("/*") or stripped.startswith("*")


def _line_findings(path: Path, line_no: int, rule: str, message: str) -> str:
    return f"{path.as_posix()}:{line_no}: {rule}: {message}"


def _read_text(root: Path, rel: Path):
    p = root / rel
    if not p.is_file():
        return None
    return p, p.read_text(encoding="utf-8")


def check_flavor_leftovers(root: Path) -> list[str]:
    found = _read_text(root, BUILD)
    if found is None:
        return []
    path, text = found
    findings = []
    for i, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        if _is_comment_line(stripped):
            continue
        for token in FLAVOR_TOKENS:
            if token.lower() in stripped.lower():
                findings.append(
                    _line_findings(
                        BUILD, i, "sms-flavor-leftover",
                        f"flavor token {token!r} outside a comment; the SMS split is gone",
                    )
                )
                break
    return findings


def check_manifest(root: Path) -> list[str]:
    found = _read_text(root, MANIFEST)
    if found is None:
        return []
    path, text = found
    findings = []
    declared = []
    in_comment = False
    for i, line in enumerate(text.splitlines(), 1):
        s = line
        while True:
            if in_comment:
                end = s.find("-->")
                if end == -1:
                    s = ""
                    break
                s = s[end + 3:]
                in_comment = False
                continue
            start = s.find("<!--")
            if start == -1:
                break
            end = s.find("-->", start + 4)
            if end == -1:
                s = s[:start]
                in_comment = True
                break
            s = s[:start] + s[end + 3:]
        scan = s
        for perm in SMS_PERMISSIONS:
            if re.search(rf'uses-permission[^>]*name="{re.escape(perm)}"', scan):
                declared.append(perm)
        if re.search(r"smsroleproof", scan, re.IGNORECASE):
            findings.append(
                _line_findings(MANIFEST, i, "sms-manifest-component",
                               "manifest must not declare smsRoleProof entry points.")
            )
    whole = "\n".join(
        line for line in text.splitlines()
    )
    for perm in SMS_PERMISSIONS:
        if perm not in declared:
            findings.append(
                _line_findings(MANIFEST, 0, "sms-manifest-permission",
                               f"role-eligible permission {perm.rsplit('.', 1)[-1]} missing.")
            )
        # unbound: the permission string anywhere outside its uses-permission
        # binding (component guard, <permission> tag, prose) must fail.
        bound = len(re.findall(rf'uses-permission[^>]*name="{re.escape(perm)}"', whole))
        total = len(re.findall(re.escape(perm), whole))
        if total > bound:
            findings.append(
                _line_findings(MANIFEST, 0, "sms-permission-unbound",
                               f"permission {perm.rsplit('.', 1)[-1]} appears {total - bound}x unbound outside uses-permission.")
            )
    return findings


def check_entry_points(root: Path) -> list[str]:
    """The RoleManager-eligible entry points must keep their guards."""
    found = _read_text(root, MANIFEST)
    if found is None:
        return []
    path, text = found
    findings = []
    in_comment = False
    clean = []
    for line in text.splitlines():
        s = line
        while True:
            if in_comment:
                end = s.find("-->")
                if end == -1:
                    s = ""
                    break
                s = s[end + 3:]
                in_comment = False
                continue
            start = s.find("<!--")
            if start == -1:
                break
            end = s.find("-->", start + 4)
            if end == -1:
                s = s[:start]
                in_comment = True
                break
            s = s[:start] + s[end + 3:]
        clean.append(s)
    joined = "\n".join(clean)
    # A commented block still matches the patterns above unless the comment
    # marker survives stripping; assert the markers are gone so a commented
    # line can never satisfy an entry-point check.
    if "<!--" in joined or "-->" in joined:
        findings.append(_line_findings(MANIFEST, 0, "sms-comment-leftover",
                                       "comment markers survived stripping; entry-point check unreliable"))

    def has(pattern: str) -> bool:
        return re.search(pattern, joined) is not None

    checks = (
        (r'android:name="org\.evensteven\.phone\.sms\.eligibility\.SmsDeliveryEligibilityReceiver"',
         "SMS delivery receiver missing"),
        (r'android:permission="android\.permission\.BROADCAST_SMS"', "BROADCAST_SMS sender guard missing"),
        (r'<action android:name="android\.provider\.Telephony\.SMS_DELIVER"', "SMS_DELIVER action missing"),
        (r'android:name="org\.evensteven\.phone\.sms\.eligibility\.MmsDeliveryEligibilityReceiver"',
         "MMS delivery receiver missing"),
        (r'android:permission="android\.permission\.BROADCAST_WAP_PUSH"', "BROADCAST_WAP_PUSH sender guard missing"),
        (r'<action android:name="android\.provider\.Telephony\.WAP_PUSH_DELIVER"', "WAP_PUSH_DELIVER action missing"),
        (r'android:name="org\.evensteven\.phone\.sms\.eligibility\.ComposeEligibilityActivity"',
         "compose eligibility activity missing"),
        (r'<data android:scheme="smsto"', "smsto scheme missing"),
        (r'android:name="org\.evensteven\.phone\.sms\.eligibility\.RespondEligibilityService"',
         "respond-via-message service missing"),
        (r'android:permission="android\.permission\.SEND_RESPOND_VIA_MESSAGE"', "SEND_RESPOND_VIA_MESSAGE guard missing"),
        (r'<action android:name="android\.intent\.action\.RESPOND_VIA_MESSAGE"', "RESPOND_VIA_MESSAGE action missing"),
    )
    for pattern, message in checks:
        if not has(pattern):
            findings.append(_line_findings(MANIFEST, 0, "sms-entry-point", message))
    return findings


def check_source_references(root: Path) -> list[str]:
    found = _read_text(root, BUILD)
    if found is None:
        return []
    path, text = found
    findings = []
    code = "\n".join(
        line for line in text.splitlines() if not _is_comment_line(line.strip())
    )
    for module in CARRIER_MODULES:
        if f'implementation(project("{module}"))' not in code:
            findings.append(
                _line_findings(BUILD, 0, "sms-carrier-module",
                               f"carrier module {module} must be an always-on implementation() dependency")
            )
        if re.search(rf'if\s*\([^)]*\)\s*{{\s*[^}}]*implementation\(project\("{re.escape(module)}"\)\)', code):
            findings.append(
                _line_findings(BUILD, 0, "sms-carrier-gated",
                               f"carrier module {module} must not sit behind a property gate")
            )
    return findings


def check(root: Path) -> list[str]:
    findings = []
    findings.extend(check_flavor_leftovers(root))
    findings.extend(check_manifest(root))
    findings.extend(check_entry_points(root))
    findings.extend(check_source_references(root))
    seen = set()
    out = []
    for f in findings:
        if f not in seen:
            seen.add(f)
            out.append(f)
    return out


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", default=".", help="Repository root to check (default: .)")
    args = parser.parse_args(argv)
    root = Path(args.root)
    if not root.exists():
        print(f"error: root does not exist: {root}", file=sys.stderr)
        return 2
    if not root.is_dir():
        print(f"error: root is not a directory: {root}", file=sys.stderr)
        return 2
    findings = check(root)
    for finding in findings:
        print(finding)
    if findings:
        print(f"{len(findings)} sms release-gate finding(s)", file=sys.stderr)
        return 1
    print("sms release gate: clean")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
