#!/usr/bin/env python3
"""testTag stability guard for the #489 remote-control seen export.

Usage:
  python3 scripts/check_test_tags.py [--root .]

Rules (all severity error):
  duplicate-tag
    The same testTag literal (Modifier.testTag("...") or a
    `testTag = "..."` argument) appears more than once in
    app/src/main. Remote refs must be globally unique and stable.
  tag-format
    A testTag literal not matching ^[a-z][a-z0-9_]*$.
  component-tag-param
    A shared interactive component listed in COMPONENT_FILES must
    declare a `testTag` parameter and apply `.testTag(` — call sites
    tag through the component, never around it.
  registry-untagged
    In files listed in REGISTRY_FILES (fully slice-A-tagged), every
    interactive call block (Button/IconButton/Switch/Checkbox/
    RadioButton/Slider/TextField/NavigationBarItem/PixelControlTile/
    SettingsSwitchRow and `.clickable` enclosing calls) must contain
    a testTag application or argument. The registry grows file by
    file as slices tag screens; it never shrinks silently (a missing
    registry file is a usage error).

Exit codes: 0 = clean; 1 = violations; 2 = usage/IO error.
"""

import re
import sys
from pathlib import Path

# Shared components that must expose a tag parameter (slice A seeds).
COMPONENT_FILES = {
    "app/src/main/java/org/evensteven/phone/ui/incall/InCallControlTile.kt",
    "app/src/main/java/org/evensteven/phone/ui/settings/SettingsSharedUi.kt",
}

# Files committed to fully-tagged interactive surfaces (grows per slice).
REGISTRY_FILES = {
    "app/src/main/java/org/evensteven/phone/ui/incall/InCallControlTile.kt",
    "app/src/main/java/org/evensteven/phone/ui/settings/SettingsSharedUi.kt",
}

TAG_LITERAL_RE = re.compile(r'''testTag\s*(?:\(\s*"([^"]+)"|=\s*"([^"]+)")''')
TAG_FORMAT_RE = re.compile(r"^[a-z][a-z0-9_]*$")

INTERACTIVE_TOKENS = (
    "Button(",
    "IconButton(",
    "Switch(",
    "Checkbox(",
    "RadioButton(",
    "Slider(",
    "TextField(",
    "NavigationBarItem(",
    "PixelControlTile(",
    "SettingsSwitchRow(",
)


def mask_strings_and_comments(text: str) -> str:
    """Blank string/comment contents, preserving offsets and newlines."""
    out = list(text)
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        if ch == "/" and i + 1 < n and text[i + 1] == "/":
            while i < n and text[i] != "\n":
                out[i] = " "
                i += 1
        elif ch == "/" and i + 1 < n and text[i + 1] == "*":
            out[i] = out[i + 1] = " "
            i += 2
            while i + 1 < n and not (text[i] == "*" and text[i + 1] == "/"):
                if text[i] != "\n":
                    out[i] = " "
                i += 1
            if i + 1 < n:
                out[i] = out[i + 1] = " "
                i += 2
        elif ch == '"':
            triple = text.startswith('"""', i)
            quote_len = 3 if triple else 1
            for k in range(quote_len):
                if i + k < n:
                    out[i + k] = " "
            i += quote_len
            while i < n:
                if text[i] == "\\" and not triple:
                    out[i] = " "
                    if i + 1 < n and text[i + 1] != "\n":
                        out[i + 1] = " "
                    i += 2
                    continue
                if triple and text.startswith('"""', i):
                    out[i] = out[i + 1] = out[i + 2] = " "
                    i += 3
                    break
                if not triple and text[i] == '"':
                    out[i] = " "
                    i += 1
                    break
                if text[i] != "\n":
                    out[i] = " "
                i += 1
        else:
            i += 1
    return "".join(out)


def call_block_end(masked: str, open_paren: int) -> int:
    """Index just past the paren-balanced block starting at open_paren."""
    depth = 0
    for idx in range(open_paren, len(masked)):
        ch = masked[idx]
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
            if depth == 0:
                return idx + 1
    return len(masked)


def line_of(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def scan(root: Path) -> list[str]:
    src_root = root / "app" / "src" / "main"
    if not src_root.is_dir():
        return [f"usage: missing source root {src_root}"]
    kt_files = sorted(p for p in src_root.rglob("*.kt") if "build" not in p.parts)
    if not kt_files:
        return [f"usage: no Kotlin files under {src_root}"]

    findings: list[str] = []
    seen_tags: dict[str, str] = {}

    for path in kt_files:
        rel = path.relative_to(root).as_posix()
        try:
            raw = path.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError) as exc:
            return [f"usage: unreadable Kotlin source {rel}: {exc}"]

        for match in TAG_LITERAL_RE.finditer(raw):
            tag = match.group(1) or match.group(2)
            where = f"{rel}:{line_of(raw, match.start())}"
            if not TAG_FORMAT_RE.match(tag):
                findings.append(f"{where}: tag-format: {tag!r} must match ^[a-z][a-z0-9_]*$")
            if tag in seen_tags:
                findings.append(f"{where}: duplicate-tag: {tag!r} already used at {seen_tags[tag]}")
            else:
                seen_tags[tag] = where

        if rel in COMPONENT_FILES:
            if "testTag:" not in raw and "testTag :" not in raw:
                findings.append(f"{rel}:1: component-tag-param: shared component must declare a testTag parameter")
            if ".testTag(" not in raw:
                findings.append(f"{rel}:1: component-tag-param: shared component must apply .testTag(")

        if rel in REGISTRY_FILES:
            masked = mask_strings_and_comments(raw)
            for token in INTERACTIVE_TOKENS:
                start = 0
                while True:
                    idx = masked.find(token, start)
                    if idx < 0:
                        break
                    open_paren = idx + len(token) - 1
                    end = call_block_end(masked, open_paren)
                    block = masked[idx:end]
                    if "testTag" not in block:
                        findings.append(
                            f"{rel}:{line_of(raw, idx)}: registry-untagged: "
                            f"{token} block has no testTag (registry file)"
                        )
                    start = end
            # `.clickable` chains: the enclosing call is hard to bound
            # lexically; require the file's clickable blocks to mention
            # testTag within the following 600 masked chars.
            start = 0
            while True:
                idx = masked.find(".clickable(", start)
                if idx < 0:
                    break
                window = masked[idx: idx + 600]
                if "testTag" not in window:
                    findings.append(
                        f"{rel}:{line_of(raw, idx)}: registry-untagged: "
                        ".clickable chain has no testTag nearby (registry file)"
                    )
                start = idx + len(".clickable(")

    for rel in sorted(COMPONENT_FILES | REGISTRY_FILES):
        if not (root / rel).is_file():
            findings.append(f"usage: listed file missing: {rel}")
    return findings


def main(argv: list[str]) -> int:
    root = Path(".")
    args = list(argv)
    while args:
        arg = args.pop(0)
        if arg == "--root" and args:
            root = Path(args.pop(0))
        else:
            print(f"usage: unknown argument {arg!r}")
            return 2
    findings = scan(root)
    usage = [f for f in findings if f.startswith("usage:")]
    violations = [f for f in findings if not f.startswith("usage:")]
    for line in violations:
        print(line)
    if usage:
        for line in usage:
            print(line)
        return 2
    print(f"{len(violations)} violation(s)")
    return 1 if violations else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
