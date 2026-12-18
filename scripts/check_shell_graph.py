#!/usr/bin/env python3
"""Audit the shell graph boundary for Play/F-Droid shell-only builds."""
from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

SHELL_DIRS = ("shell", "shell-ui", "shell-settings")
FORBIDDEN_PROJECTS = {
    ":app",
    ":feature-api",
    ":screening-core",
    ":sip-api",
}
FORBIDDEN_PROJECT_PREFIXES = (":sms-",)
ENGINE_TOKENS = ("org.linphone", "libbaresip", "linphone")
BUILD_FILE_NAMES = ("build.gradle.kts", "build.gradle")

PROJECT_RE = re.compile(r"""project\(\s*["']([^"']+)["']\s*\)""")


def strip_comments(text: str) -> str:
    """Remove // and /* */ comments while preserving line structure."""
    out: list[str] = []
    i = 0
    n = len(text)
    block = False
    line = False
    while i < n:
        ch = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if block:
            if ch == "*" and nxt == "/":
                block = False
                out.append(" ")
                i += 2
            elif ch == "\n":
                out.append("\n")
                i += 1
            else:
                i += 1
            continue
        if line:
            if ch == "\n":
                line = False
                out.append("\n")
                i += 1
            else:
                i += 1
            continue
        if ch == "/" and nxt == "*":
            block = True
            out.append(" ")
            i += 2
            continue
        if ch == "/" and nxt == "/":
            line = True
            out.append(" ")
            i += 2
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def iter_build_files(root: Path):
    for name in SHELL_DIRS:
        base = root / name
        if not base.is_dir():
            continue
        for build_name in BUILD_FILE_NAMES:
            path = base / build_name
            if path.is_file():
                yield path


def check_shell_dependencies(root: Path) -> list[str]:
    findings: list[str] = []
    for path in sorted(iter_build_files(root)):
        text = strip_comments(path.read_text(encoding="utf-8"))
        rel = path.relative_to(root)
        for match in PROJECT_RE.finditer(text):
            dep = match.group(1)
            if dep in FORBIDDEN_PROJECTS or dep.startswith(FORBIDDEN_PROJECT_PREFIXES):
                findings.append(
                    f"{rel}: shell-graph-dependency: forbidden project dependency {dep}"
                )
        lower = text.lower()
        for token in ENGINE_TOKENS:
            if token in lower:
                findings.append(
                    f"{rel}: shell-graph-dependency: forbidden engine dependency token '{token}'"
                )
                break
    return findings


def check_settings(root: Path) -> list[str]:
    settings = root / "settings.gradle.kts"
    if not settings.is_file():
        return [f"{settings.relative_to(root) if root in settings.parents else settings}: shell-graph-settings: missing settings.gradle.kts"]
    # Check relative name when possible
    try:
        rel = settings.relative_to(root)
    except ValueError:
        rel = settings
    text = strip_comments(settings.read_text(encoding="utf-8"))
    # Require the shellOnly conditional inclusion of the non-shell modules.
    # Accept the canonical pattern: a shellOnly property guard around the
    # include(...) that contains the non-shell modules.
    has_shell_only_guard = bool(
        re.search(r"""shellOnly""", text)
        and re.search(r"""isPresent""", text)
    )
    has_non_shell_include = bool(
        re.search(r"""include\(\s*":app"\s*,\s*":feature-api"\s*,\s*":screening-core"\s*\)""", text)
    )
    has_sms_include = bool(re.search(r"""include\(\s*":sms-persistence"\s*,\s*":sms-provider"\s*,\s*":sms-inbound"\s*\)""", text))
    # The conditional must gate the non-shell includes (i.e. the guard appears
    # and the includes appear; structurally the guard wraps them in the real
    # file). We also require the guard to be a negative/conditional form (if ! / if not present) is not strictly
    # required by name, but we must confirm "conditional inclusion" exists.
    # Minimal robust check: shellOnly guard present AND both non-shell includes present.
    # A missing guard means non-shell modules are unconditionally included.
    if not (has_shell_only_guard and has_non_shell_include and has_sms_include):
        # Be specific to aid diagnosis.
        if not has_shell_only_guard:
            return [f"{rel}: shell-graph-settings: missing shellOnly conditional inclusion of non-shell modules"]
        if not (has_non_shell_include and has_sms_include):
            return [f"{rel}: shell-graph-settings: missing shellOnly conditional inclusion of non-shell modules"]
    # Also ensure the includes are inside a conditional block guarded by shellOnly.
    # Verify the guard appears before the includes (same block structure).
    guard_match = re.search(r"""if\s*\(.*shellOnly.*\)\s*\{""", text, re.DOTALL)
    if not guard_match:
        return [f"{rel}: shell-graph-settings: missing shellOnly conditional inclusion of non-shell modules"]
    # Check that the non-shell includes are within the guarded block by confirming
    # they appear after the guard opening.
    guard_pos = guard_match.start()
    app_pos = re.search(r"""include\(\s*":app"\s*,""", text)
    sms_pos = re.search(r"""include\(\s*":sms-persistence"\s*,""", text)
    if app_pos is None or sms_pos is None:
        return [f"{rel}: shell-graph-settings: missing shellOnly conditional inclusion of non-shell modules"]
    if app_pos.start() < guard_pos or sms_pos.start() < guard_pos:
        return [f"{rel}: shell-graph-settings: missing shellOnly conditional inclusion of non-shell modules"]
    return []


def check(root: Path) -> list[str]:
    findings = []
    findings.extend(check_shell_dependencies(root))
    findings.extend(check_settings(root))
    return findings


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument(
        "--root",
        type=Path,
        default=Path("."),
        help="Repository root to check (default: current directory)",
    )
    args = parser.parse_args(argv)
    root = args.root
    if not root.exists():
        print(f"{root}: root does not exist", file=sys.stderr)
        return 2
    if not root.is_dir():
        print(f"{root}: root is not a directory", file=sys.stderr)
        return 2
    try:
        findings = check(root)
    except OSError as exc:
        print(f"{root}: {exc}", file=sys.stderr)
        return 2
    if findings:
        for finding in findings:
            print(finding, file=sys.stderr)
        return 1
    print("shell graph ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
