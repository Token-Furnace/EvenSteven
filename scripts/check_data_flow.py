#!/usr/bin/env python3
"""Data-flow inventory checker (issue #4). Stdlib only.

Verifies that AndroidManifest permissions and declared components are
documented in docs/DATA-FLOW.md, and flags doc mentions that do not
correspond to a manifest declaration.

Usage:
  python3 scripts/check_data_flow.py [--root .]

Findings are printed as ``path:line: rule: message`` (one per line) to
stdout, followed by a summary line. Exit codes:
  0 = clean (no FAIL/WARN findings)
  1 = one or more FAIL or WARN findings
  2 = usage/IO error (missing root/manifest/doc, unreadable or unparsable input)

Rules:
  undeclared-in-doc  FAIL  a manifest permission or declared component
                           (service/receiver/activity/provider) is not
                           mentioned anywhere in docs/DATA-FLOW.md
                           (by permission name or component class name)
  doc-only-mention   WARN  DATA-FLOW.md mentions a permission or component
                           name that is absent from all scanned manifests

Scanning scope:
  app/src/main/AndroidManifest.xml plus any other AndroidManifest.xml under
  shell*/src/main/ or feature-push-android/src/main/ discovered under
  --root. HTML comments in DATA-FLOW.md are stripped before matching so
  comment-only mentions do not count.
"""

from __future__ import annotations

import argparse
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID = "{http://schemas.android.com/apk/res/android}"
COMPONENT_TAGS = {"service", "receiver", "activity", "provider"}
PERMISSION_RE = re.compile(r"\bandroid\.permission\.[A-Z0-9_]+\b")
# Component-like simple class names mentioned in docs (heuristic for WARN).
COMPONENT_NAME_RE = re.compile(r"\b([A-Z][A-Za-z0-9]+(?:Activity|Service|Receiver|Provider))\b")
# Platform Telecom abstract classes the inventory legitimately references
# in prose (e.g. "self-managed VoIP ConnectionService"). They are not app
# components and must not raise doc-only-mention warnings; app components
# use distinct simple names (VoipConnectionService, EvenStevenInCallService,
# ScreeningCallScreeningService).
PLATFORM_COMPONENT_NAMES = {"ConnectionService", "InCallService", "CallScreeningService"}
HTML_COMMENT_RE = re.compile(r"<!--.*?-->", re.DOTALL)


class CheckerError(Exception):
    """Usage/IO error -> exit 2."""


def rel_posix(root: Path, path: Path) -> str:
    try:
        return path.resolve().relative_to(root.resolve()).as_posix()
    except Exception:
        try:
            return path.relative_to(root).as_posix()
        except Exception:
            return path.as_posix()


def read_text(path: Path, label: str) -> str:
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except OSError as e:
        raise CheckerError(f"unreadable {label}: {path}: {e}") from e


def parse_manifest(path: Path, label: str) -> ET.Element:
    try:
        return ET.parse(path).getroot()
    except ET.ParseError as e:
        raise CheckerError(f"unparsable {label}: {path}: {e}") from e
    except OSError as e:
        raise CheckerError(f"unreadable {label}: {path}: {e}") from e


def _in_scope_manifest(root: Path, path: Path) -> bool:
    """True for app/src/main, shell*/src/main and feature-push-android manifests."""
    try:
        rel = path.resolve().relative_to(root.resolve()).as_posix()
    except Exception:
        rel = path.as_posix()
    if rel in ("app/src/main/AndroidManifest.xml", "app/src/visualVoicemailOn/AndroidManifest.xml"):
        return True
    # #19 slice 2: the push receiver/service moved out of the app manifest;
    # keep the inventory check whole by scanning their library manifest.
    if rel == "feature-push-android/src/main/AndroidManifest.xml":
        return True
    # shell*/src/main/AndroidManifest.xml (e.g. shell, shell-ui, shell-settings)
    parts = rel.split("/")
    return (
        len(parts) == 4
        and parts[0].startswith("shell")
        and parts[1] == "src"
        and parts[2] == "main"
        and parts[3] == "AndroidManifest.xml"
    )


def discover_manifests(root: Path) -> list[Path]:
    """Discover manifests in scope: app/src/main + shell*/src/main.

    Scans the tree at runtime (no hardcoded manifest list beyond the scope
    rule) so packet trees that include/exclude shell modules are handled.
    """
    found: list[Path] = []
    for path in sorted(root.rglob("AndroidManifest.xml")):
        if not path.is_file():
            continue
        if _in_scope_manifest(root, path):
            found.append(path)
    # Deduplicate while preserving order.
    seen: set[Path] = set()
    unique: list[Path] = []
    for p in found:
        rp = p.resolve()
        if rp in seen:
            continue
        seen.add(rp)
        unique.append(p)
    return unique


def line_number_for(text: str, needle: str) -> int:
    """1-based line number of first occurrence of needle, else 1."""
    idx = text.find(needle)
    if idx < 0:
        return 1
    return text.count("\n", 0, idx) + 1


def line_number_for_name_attr(text: str, name: str) -> int:
    """Best-effort line number for an android:name="..." declaration."""
    # Try common attribute forms.
    patterns = [
        f'android:name="{name}"',
        f"android:name='{name}'",
    ]
    for pat in patterns:
        idx = text.find(pat)
        if idx >= 0:
            return text.count("\n", 0, idx) + 1
    # Fallback: bare name string.
    return line_number_for(text, name)


def simple_class_name(name: str) -> str:
    """Return the simple class name from an android:name value."""
    # Handles ".Foo", "org.example.Foo", "Foo"
    if not name:
        return name
    return name.rsplit(".", 1)[-1]


def normalize_component_name(name: str, package: str | None) -> str:
    """Expand a manifest component name to a fully-qualified name when possible."""
    if not name:
        return name
    if name.startswith("."):
        if package:
            return package + name
        return name
    if "." not in name and package:
        # Unqualified name in manifest resolves within package.
        return package + "." + name
    return name


def collect_manifest_items(manifests: list[Path], root: Path) -> tuple[list[dict], list[dict]]:
    """Return (permissions, components) discovered from manifests.

    Each item is a dict with keys: kind, name, simple, manifest_rel, line.
    """
    permissions: list[dict] = []
    components: list[dict] = []
    seen_perms: set[tuple[str, str]] = set()
    seen_comps: set[tuple[str, str]] = set()

    for manifest in manifests:
        label = rel_posix(root, manifest)
        text = read_text(manifest, f"manifest {label}")
        tree_root = parse_manifest(manifest, label)
        package = tree_root.get("package")

        # Permissions (uses-permission / uses-permission-* nodes, plus
        # android:permission attributes on components such as BIND_* service
        # binding permissions declared in the manifest).
        for node in tree_root.iter():
            if node.tag == "uses-permission" or node.tag.startswith("uses-permission-"):
                name = node.get(ANDROID + "name")
                if not name:
                    continue
                key = (label, name)
                if key in seen_perms:
                    continue
                seen_perms.add(key)
                permissions.append(
                    {
                        "kind": "permission",
                        "name": name,
                        "simple": name,
                        "manifest_rel": label,
                        "line": line_number_for_name_attr(text, name),
                    }
                )
            if node.tag in COMPONENT_TAGS:
                perm = node.get(ANDROID + "permission")
                if not perm:
                    continue
                key = (label, perm)
                if key in seen_perms:
                    continue
                seen_perms.add(key)
                permissions.append(
                    {
                        "kind": "permission",
                        "name": perm,
                        "simple": perm,
                        "manifest_rel": label,
                        "line": line_number_for_name_attr(text, perm),
                    }
                )

        # Components
        for node in tree_root.iter():
            if node.tag not in COMPONENT_TAGS:
                continue
            name = node.get(ANDROID + "name")
            if not name:
                continue
            key = (label, name)
            if key in seen_comps:
                continue
            seen_comps.add(key)
            fqcn = normalize_component_name(name, package)
            components.append(
                {
                    "kind": node.tag,
                    "name": name,
                    "fqcn": fqcn,
                    "simple": simple_class_name(name),
                    "manifest_rel": label,
                    "line": line_number_for_name_attr(text, name),
                }
            )

    return permissions, components


def strip_html_comments(text: str) -> str:
    return HTML_COMMENT_RE.sub("", text)


def doc_mentions_permission(doc_text: str, perm_name: str) -> bool:
    return perm_name in doc_text


def doc_mentions_component(doc_text: str, comp: dict) -> bool:
    """Return True if the doc mentions a component by name or class name."""
    candidates = {comp["name"], comp["simple"]}
    fqcn = comp.get("fqcn") or ""
    if fqcn:
        candidates.add(fqcn)
    # Also consider the name without a leading dot as written.
    name = comp["name"]
    if name.startswith("."):
        candidates.add(name[1:])
    for cand in candidates:
        if not cand:
            continue
        if cand in doc_text:
            return True
    return False


def collect_doc_permission_mentions(doc_text: str) -> list[tuple[str, int]]:
    """Return [(permission_name, line_number), ...] from doc text."""
    mentions: list[tuple[str, int]] = []
    for m in PERMISSION_RE.finditer(doc_text):
        name = m.group(0)
        line = doc_text.count("\n", 0, m.start()) + 1
        mentions.append((name, line))
    return mentions


def collect_doc_component_mentions(doc_text: str) -> list[tuple[str, int]]:
    """Return [(simple_class_name, line_number), ...] heuristic mentions."""
    mentions: list[tuple[str, int]] = []
    for m in COMPONENT_NAME_RE.finditer(doc_text):
        name = m.group(1)
        line = doc_text.count("\n", 0, m.start()) + 1
        mentions.append((name, line))
    return mentions


def check(root: Path) -> list[dict]:
    if not root.is_dir():
        raise CheckerError(f"root is not a directory: {root}")

    doc_path = root / "docs" / "DATA-FLOW.md"
    if not doc_path.is_file():
        raise CheckerError(f"missing DATA-FLOW.md: {doc_path}")

    manifests = discover_manifests(root)
    if not manifests:
        raise CheckerError(
            "no AndroidManifest.xml found in scope "
            "(expected app/src/main/AndroidManifest.xml and/or shell*/src/main/AndroidManifest.xml)"
        )
    # Validate manifests are readable/parseable up front.
    for m in manifests:
        read_text(m, f"manifest {rel_posix(root, m)}")
        parse_manifest(m, rel_posix(root, m))

    permissions, components = collect_manifest_items(manifests, root)

    doc_raw = read_text(doc_path, "DATA-FLOW.md")
    doc_text = strip_html_comments(doc_raw)
    doc_rel = rel_posix(root, doc_path)

    findings: list[dict] = []

    # FAIL: manifest permission/component not mentioned in doc.
    for perm in permissions:
        if not doc_mentions_permission(doc_text, perm["name"]):
            findings.append(
                {
                    "path": perm["manifest_rel"],
                    "line": perm["line"],
                    "rule": "undeclared-in-doc",
                    "severity": "FAIL",
                    "message": f"permission {perm['name']} is not mentioned in {doc_rel}",
                }
            )

    for comp in components:
        if not doc_mentions_component(doc_text, comp):
            findings.append(
                {
                    "path": comp["manifest_rel"],
                    "line": comp["line"],
                    "rule": "undeclared-in-doc",
                    "severity": "FAIL",
                    "message": (
                        f"{comp['kind']} {comp['name']} (class {comp['simple']}) "
                        f"is not mentioned in {doc_rel}"
                    ),
                }
            )

    # WARN: doc mentions permission/component absent from manifests.
    manifest_perm_names = {p["name"] for p in permissions}
    seen_doc_perm_warns: set[str] = set()
    for name, line in collect_doc_permission_mentions(doc_text):
        if name in manifest_perm_names or name in seen_doc_perm_warns:
            continue
        seen_doc_perm_warns.add(name)
        findings.append(
            {
                "path": doc_rel,
                "line": line,
                "rule": "doc-only-mention",
                "severity": "WARN",
                "message": f"permission {name} is mentioned in doc but absent from scanned manifests",
            }
        )

    manifest_component_simple = {c["simple"] for c in components}
    manifest_component_names = set()
    for c in components:
        manifest_component_names.add(c["name"])
        manifest_component_names.add(c.get("fqcn") or "")
        manifest_component_names.add(c["simple"])
        if c["name"].startswith("."):
            manifest_component_names.add(c["name"][1:])

    seen_doc_comp_warns: set[str] = set()
    for name, line in collect_doc_component_mentions(doc_text):
        if (
            name in manifest_component_simple
            or name in PLATFORM_COMPONENT_NAMES
            or name in seen_doc_comp_warns
        ):
            continue
        # Only warn when the name looks like it refers to an Android component
        # (the regex already constrains this) and is not a manifest component.
        # Avoid warning for generic words by requiring it's not present as any
        # known manifest name form? (already checked simple).
        # Also skip if the full name appears as a manifest component FQCN suffix
        # in a different form — simple name check is enough.
        seen_doc_comp_warns.add(name)
        findings.append(
            {
                "path": doc_rel,
                "line": line,
                "rule": "doc-only-mention",
                "severity": "WARN",
                "message": (
                    f"component {name} is mentioned in doc but absent from scanned manifests"
                ),
            }
        )

    # Stable ordering: FAILs then WARNs, then path/line/rule/message.
    severity_order = {"FAIL": 0, "WARN": 1}
    findings.sort(
        key=lambda f: (
            severity_order.get(f["severity"], 9),
            f["path"],
            f["line"],
            f["rule"],
            f["message"],
        )
    )
    return findings


def format_finding(f: dict) -> str:
    return f"{f['path']}:{f['line']}: {f['rule']}: {f['message']}"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--root",
        default=".",
        help="Repository root to scan (default: current directory).",
    )
    args = parser.parse_args(argv)

    root = Path(args.root)
    try:
        findings = check(root)
    except CheckerError as e:
        print(f"error: {e}", file=sys.stderr)
        return 2

    for f in findings:
        print(format_finding(f))

    fails = sum(1 for f in findings if f["severity"] == "FAIL")
    warns = sum(1 for f in findings if f["severity"] == "WARN")
    print(f"{len(findings)} finding(s): {fails} fail, {warns} warn")
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main())
