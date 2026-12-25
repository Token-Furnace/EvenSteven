#!/usr/bin/env python3
"""Compose accessibility heuristic check (issue #8). Stdlib only.

Usage:
  python3 scripts/check_a11y.py [--root .] [--allowlist scripts/a11y_allowlist.txt]

Scans Kotlin sources under ``app/src/main/**/*.kt`` and
``shell*/src/main/**/*.kt`` (skipping any ``build/`` directory) with
brace/paren-balanced block scanning on a string/comment-masked copy of
each file (offsets and line numbers preserved). No fixed line windows.

Rules (severity):
  iconbutton-unlabeled (error)
    An ``IconButton(...)`` call (argument list plus trailing content
    lambda) containing ``contentDescription = null`` and containing
    neither a non-null ``contentDescription`` nor
    ``semantics``/``clearAndSetSemantics``.
  clickable-unlabeled (warning)
    A ``.clickable``/``.combinedClickable`` whose enclosing call (the
    call whose argument list holds the modifier chain, plus its
    trailing content lambda) contains no non-null
    ``contentDescription``, no ``semantics``/``clearAndSetSemantics``
    and no ``Text(``. Labels in sibling blocks outside the enclosing
    call do not count.
  touch-target (warning)
    A ``.size(N.dp)``/``.height(N.dp)`` with N < 48 in the argument
    list of an ``IconButton`` or of the enclosing call holding a
    ``.clickable``. Sizes on inner icon glyphs (trailing lambda) are
    deliberately not counted: they do not size the touch target.
  fixed-font-size (info)
    A ``fontSize = N.sp`` literal (including conditional/when value
    expressions) that is not inside a
    ``MaterialTheme.typography....copy(...)`` argument list.
  maxlines-truncation (info)
    ``maxLines = 1`` where the ``Text`` call's own argument list or
    its immediate parent call's argument list sets ``.height(N.dp)``
    (e.g. a fixed-height ``Button`` directly wrapping the text).
    Heights on more distant ancestors are not counted, so a tall
    screen container does not taint every label inside it.

Allowlist (``--allowlist``, default ``<root>/scripts/a11y_allowlist.txt``):
  One entry per line: ``rule path[:match-substring] # reason``.
  ``path`` is the root-relative POSIX path; ``match-substring`` (a
  single whitespace-free token) must occur in the finding's block
  text. A reason after ``#`` is REQUIRED on every entry: a malformed
  line (no ``#`` reason, unknown rule, wrong token count) is a usage
  error and exits 2. Blank lines and lines starting with ``#`` are
  ignored. Stale entries (matching no finding) are reported and exit
  1 (fail-closed, mirroring the locale-parity checker). Errors and
  warnings are suppressed only via the allowlist; info findings never
  affect the exit code.

Output: ``path:line: RULE: message`` per finding, then a summary
``N violation(s): X error, Y warning, Z allowlisted`` (plus a stale
count when nonzero, and a separate info count line).

Exit codes: 0 = no non-allowlisted error/warning findings;
1 = violations or stale allowlist entries; 2 = usage/IO error
(missing root, missing/unreadable/malformed allowlist, unreadable or
unparsable Kotlin source, no Kotlin files discovered). Exit 2 is
never a fake pass.
"""

import argparse
import bisect
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

RULE_SEVERITY = {
    "iconbutton-unlabeled": "error",
    "clickable-unlabeled": "warning",
    "touch-target": "warning",
    "fixed-font-size": "info",
    "maxlines-truncation": "info",
}

ICON_BUTTON_RE = re.compile(r"\bIconButton\s*\(")
CLICKABLE_RE = re.compile(r"\.(?:combinedClickable|clickable)\b")
CD_NULL_RE = re.compile(r"\bcontentDescription\s*=\s*null\b")
CD_ASSIGN_RE = re.compile(r"\bcontentDescription\s*=\s*(\S+)")


def has_non_null_content_description(region):
    """True when a ``contentDescription = <value>`` assignment's first
    value token is not ``null``. Token-based (not a lookahead regex)
    because ``\\s*(?!null)`` backtracks and matches the space before
    ``null``. Masked string literals count as non-null: their first
    token is the following ``,``/``)`` punctuation, never ``null``.
    """
    for m in CD_ASSIGN_RE.finditer(region):
        if m.group(1).rstrip(",)").rstrip(",") != "null":
            return True
    return False
SEMANTICS_RE = re.compile(r"\b(?:semantics|clearAndSetSemantics)\b")
TEXT_RE = re.compile(r"\bText\s*\(")
SIZE_DP_RE = re.compile(r"\.(size|height)\(\s*(\d+(?:\.\d+)?)\.dp\s*\)")
HEIGHT_DP_RE = re.compile(r"\.height\(\s*(\d+(?:\.\d+)?)\.dp\s*\)")
FONT_SIZE_RE = re.compile(r"\bfontSize\s*=")
SP_LITERAL_RE = re.compile(r"(\d+(?:\.\d+)?)\.sp\b")
MAX_LINES_RE = re.compile(r"\bmaxLines\s*=\s*1\b")
TYPGRAPHY_TAIL_RE = re.compile(r"MaterialTheme\.typography(?:\.\w+)?\s*$")

MIN_TOUCH_DP = 48.0
# maxLines is checked against the Text call itself and its immediate
# parent call only (see module docstring).
MAXLINES_ANCESTOR_LIMIT = 2


@dataclass
class Finding:
    path: str
    line: int
    rule: str
    message: str
    match_text: str

    @property
    def severity(self):
        return RULE_SEVERITY[self.rule]


@dataclass
class AllowEntry:
    rule: str
    path: str
    match: str  # None when entry has no :match-substring
    reason: str
    lineno: int
    used: bool = field(default=False)


def mask_kotlin(text):
    """Blank out comments, string and char literals (keeping newlines).

    The result has the same length as ``text`` so offsets and line
    numbers from the masked text map onto the original source. Kotlin
    block comments nest; template strings are handled because the
    whole literal is blanked.
    """
    out = list(text)
    n = len(text)
    i = 0

    def blank(a, b):
        for k in range(a, min(b, n)):
            if out[k] not in "\n\r":
                out[k] = " "

    while i < n:
        two = text[i : i + 2]
        if two == "//":
            j = text.find("\n", i)
            j = n if j == -1 else j
            blank(i, j)
            i = j
        elif two == "/*":
            depth = 1
            j = i + 2
            while j < n and depth:
                if text[j : j + 2] == "/*":
                    depth += 1
                    j += 2
                elif text[j : j + 2] == "*/":
                    depth -= 1
                    j += 2
                else:
                    j += 1
            blank(i, j)
            i = j
        elif text[i : i + 3] == '"""':
            j = text.find('"""', i + 3)
            end = n if j == -1 else j + 3
            blank(i, end)
            i = end
        elif text[i] == '"':
            j = i + 1
            while j < n:
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == '"':
                    j += 1
                    break
                if text[j] == "\n":
                    break
                j += 1
            blank(i, j)
            i = j
        elif text[i] == "'":
            # Char literal only when a closing quote is nearby;
            # otherwise treat the apostrophe as ordinary code text.
            j = i + 1
            closed = False
            while j < n and j - i <= 10 and text[j] != "\n":
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == "'":
                    closed = True
                    j += 1
                    break
                j += 1
            if closed:
                blank(i, j)
                i = j
            else:
                i += 1
        else:
            i += 1
    return "".join(out)


def bracket_matches(masked):
    """Map bracket offsets to their partners; ValueError if unbalanced."""
    pairs = {")": "(", "}": "{", "]": "["}
    stack = []
    match = {}
    for i, ch in enumerate(masked):
        if ch in "({[":
            stack.append((ch, i))
        elif ch in ")}]":
            if not stack or stack[-1][0] != pairs[ch]:
                raise ValueError(f"unbalanced {ch!r} at offset {i}")
            _, opening = stack.pop()
            match[opening] = i
            match[i] = opening
    if stack:
        ch, opening = stack[-1]
        raise ValueError(f"unbalanced {ch!r} at offset {opening}")
    return match


@dataclass
class CallSpan:
    open: int  # offset of '('
    close: int  # offset of matching ')'
    end: int  # close, or end of trailing-lambda '{' block when present


def call_span(masked, match, opening):
    """Span for the '(' at ``opening`` extended over a trailing lambda."""
    close = match[opening]
    j = close + 1
    while j < len(masked) and masked[j] in " \t\r\n":
        j += 1
    end = close
    if j < len(masked) and masked[j] == "{":
        end = match[j]
    return CallSpan(opening, close, end)


def normalize(text):
    return " ".join(text.split())


class FileChecker:
    def __init__(self, rel_path, masked):
        self.rel_path = rel_path
        self.masked = masked
        self.match = bracket_matches(masked)
        self.line_starts = [0] + [
            i + 1 for i, ch in enumerate(masked) if ch == "\n"
        ]
        self.parens = [i for i in self.match if masked[i] == "("]
        self.spans = {p: call_span(masked, self.match, p) for p in self.parens}
        self.findings = []

    def line_of(self, pos):
        return bisect.bisect_right(self.line_starts, pos)

    def add(self, rule, pos, message, match_text):
        self.findings.append(
            Finding(self.rel_path, self.line_of(pos), rule, message, match_text)
        )

    def enclosing_paren(self, pos):
        best = None
        for p in self.parens:
            if p < pos < self.match[p]:
                if best is None or self.match[p] - p < self.match[best] - best:
                    best = p
        return best

    def containing_spans(self, pos):
        spans = [
            s for s in self.spans.values() if s.open <= pos <= s.end
        ]
        spans.sort(key=lambda s: s.end - s.open)
        return spans

    def region(self, span):
        return self.masked[span.open : span.end + 1]

    def interior(self, span):
        return self.masked[span.open + 1 : span.close]

    # -- rules -----------------------------------------------------

    def check_touch_targets(self, span, where, match_region):
        interior = self.interior(span)
        match_text = normalize(match_region)
        for m in SIZE_DP_RE.finditer(interior):
            value = float(m.group(2))
            if value < MIN_TOUCH_DP:
                shown = str(int(value)) if value == int(value) else str(value)
                self.add(
                    "touch-target",
                    span.open + 1 + m.start(),
                    f".{m.group(1)}({shown}.dp) below 48dp minimum inside {where}",
                    match_text,
                )

    def check_icon_buttons(self):
        for m in ICON_BUTTON_RE.finditer(self.masked):
            opening = m.end() - 1
            span = self.spans[opening]
            region = self.region(span)
            if (
                CD_NULL_RE.search(region)
                and not has_non_null_content_description(region)
                and not SEMANTICS_RE.search(region)
            ):
                self.add(
                    "iconbutton-unlabeled",
                    m.start(),
                    "IconButton with contentDescription = null and no "
                    "non-null label or semantics",
                    normalize(region),
                )
            self.check_touch_targets(span, "IconButton", region)

    def check_clickables(self):
        for m in CLICKABLE_RE.finditer(self.masked):
            anchor = m.start()
            opening = self.enclosing_paren(anchor)
            if opening is None:
                # No enclosing call (e.g. a Modifier variable): fall
                # back to the clickable's own argument list plus
                # trailing handler lambda.
                j = m.end()
                while j < len(self.masked) and self.masked[j] in " \t\r\n":
                    j += 1
                if j < len(self.masked) and self.masked[j] == "(":
                    span = self.spans[j]
                elif j < len(self.masked) and self.masked[j] == "{":
                    span = CallSpan(j, j, self.match[j])
                else:
                    continue
            else:
                span = self.spans[opening]
            region = self.region(span)
            if (
                not has_non_null_content_description(region)
                and not SEMANTICS_RE.search(region)
                and not TEXT_RE.search(region)
            ):
                self.add(
                    "clickable-unlabeled",
                    anchor,
                    "clickable surface with no non-null contentDescription, "
                    "semantics, or Text in its enclosing block",
                    normalize(region),
                )
            self.check_touch_targets(span, "clickable", region)

    def _is_typography_copy(self, opening):
        j = opening - 1
        while j >= 0 and self.masked[j] in " \t\r\n":
            j -= 1
        end = j + 1
        start = end - len(".copy")
        if start < 0 or self.masked[start:end] != ".copy":
            return False
        prefix = self.masked[max(0, start - 200) : start]
        return TYPGRAPHY_TAIL_RE.search(prefix) is not None

    def _font_size_literals(self, start):
        depth = 0
        i = start
        while i < len(self.masked):
            ch = self.masked[i]
            if ch in "([{":
                depth += 1
            elif ch in ")]}":
                if depth == 0:
                    break
                depth -= 1
            elif ch in ",;" and depth == 0:
                break
            i += 1
        return [
            (m.group(1), start + m.start())
            for m in SP_LITERAL_RE.finditer(self.masked[start:i])
        ]

    def check_font_sizes(self):
        for m in FONT_SIZE_RE.finditer(self.masked):
            literals = self._font_size_literals(m.end())
            if not literals:
                continue
            enclosing = [
                p for p in self.parens if p < m.start() < self.match[p]
            ]
            if any(self._is_typography_copy(p) for p in enclosing):
                continue
            for value, pos in literals:
                self.add(
                    "fixed-font-size",
                    pos,
                    f"fontSize = {value}.sp outside MaterialTheme.typography",
                    normalize(self.masked[m.start() : pos + len(value) + 3]),
                )

    def check_max_lines(self):
        for m in MAX_LINES_RE.finditer(self.masked):
            pos = m.start()
            for span in self.containing_spans(pos)[:MAXLINES_ANCESTOR_LIMIT]:
                hit = HEIGHT_DP_RE.search(self.interior(span))
                if hit:
                    self.add(
                        "maxlines-truncation",
                        pos,
                        f"maxLines = 1 inside fixed-height "
                        f"({hit.group(1)}dp) container may truncate at "
                        f"large font scale",
                        normalize(self.region(span)),
                    )
                    break

    def run(self):
        self.check_icon_buttons()
        self.check_clickables()
        self.check_font_sizes()
        self.check_max_lines()
        # Deduplicate identical findings (e.g. a size seen via both an
        # IconButton and an enclosing clickable argument list).
        seen = set()
        unique = []
        for f in self.findings:
            key = (f.rule, f.path, f.line, f.message)
            if key not in seen:
                seen.add(key)
                unique.append(f)
        return unique


def discover_files(root):
    bases = []
    app_main = root / "app" / "src" / "main"
    if app_main.is_dir():
        bases.append(app_main)
    # #remote-removal: the app-side remote-control sources moved to the gated
    # full source set (lab builds); keep scanning them for accessibility rules.
    remote_full = root / "app" / "src" / "remoteControlFull" / "java"
    if remote_full.is_dir():
        bases.append(remote_full)
    for child in sorted(root.glob("shell*")):
        if child.is_dir():
            main = child / "src" / "main"
            if main.is_dir():
                bases.append(main)
    files = set()
    for base in bases:
        for p in base.rglob("*.kt"):
            if "build" in p.relative_to(root).parts:
                continue
            files.add(p)
    return sorted(files)


def parse_allowlist(path):
    """Return (entries, error_message_or_None)."""
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except (OSError, UnicodeDecodeError) as e:
        return None, f"unreadable allowlist {path}: {e}"
    entries = []
    for lineno, raw in enumerate(lines, 1):
        stripped = raw.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if "#" not in raw:
            return None, (
                f"malformed allowlist {path}:{lineno}: missing "
                f"'# reason': {stripped!r}"
            )
        left, reason = raw.split("#", 1)
        reason = reason.strip()
        if not reason:
            return None, (
                f"malformed allowlist {path}:{lineno}: empty reason "
                f"after '#': {stripped!r}"
            )
        parts = left.strip().split()
        if len(parts) != 2:
            return None, (
                f"malformed allowlist {path}:{lineno}: expected "
                f"'rule path[:match] # reason': {stripped!r}"
            )
        rule, pathspec = parts
        if rule not in RULE_SEVERITY:
            return None, (
                f"malformed allowlist {path}:{lineno}: unknown rule "
                f"{rule!r}"
            )
        if ":" in pathspec:
            entry_path, match = pathspec.split(":", 1)
            if not entry_path or not match:
                return None, (
                    f"malformed allowlist {path}:{lineno}: bad "
                    f"path[:match]: {stripped!r}"
                )
        else:
            entry_path, match = pathspec, None
        entries.append(AllowEntry(rule, entry_path, match, reason, lineno))
    return entries, None


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--root", default=".", help="repository root")
    ap.add_argument(
        "--allowlist",
        default=None,
        help="allowlist path (default: <root>/scripts/a11y_allowlist.txt)",
    )
    args = ap.parse_args(argv)

    root = Path(args.root)
    if not root.is_dir():
        print(f"check_a11y: error: missing root {root}", file=sys.stderr)
        return 2

    allowlist = (
        Path(args.allowlist)
        if args.allowlist is not None
        else root / "scripts" / "a11y_allowlist.txt"
    )
    if not allowlist.is_file():
        print(
            f"check_a11y: error: unreadable allowlist {allowlist}",
            file=sys.stderr,
        )
        return 2
    entries, error = parse_allowlist(allowlist)
    if error:
        print(f"check_a11y: error: {error}", file=sys.stderr)
        return 2

    files = discover_files(root)
    if not files:
        print(
            f"check_a11y: error: no Kotlin files found under "
            f"{root}/app/src/main or {root}/shell*/src/main",
            file=sys.stderr,
        )
        return 2

    findings = []
    for path in files:
        rel = path.relative_to(root).as_posix()
        try:
            text = path.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError) as e:
            print(
                f"check_a11y: error: unreadable source {rel}: {e}",
                file=sys.stderr,
            )
            return 2
        try:
            checker = FileChecker(rel, mask_kotlin(text))
            findings.extend(checker.run())
        except ValueError as e:
            print(
                f"check_a11y: error: unparsable source {rel}: {e}",
                file=sys.stderr,
            )
            return 2

    findings.sort(key=lambda f: (f.path, f.line, f.rule))

    allowlisted = 0
    violations = []
    info_count = 0
    for finding in findings:
        matched = [
            e
            for e in entries
            if e.rule == finding.rule
            and e.path == finding.path
            and (e.match is None or e.match in finding.match_text)
        ]
        if matched:
            for entry in matched:
                entry.used = True
            allowlisted += 1
            continue
        if finding.severity == "info":
            info_count += 1
        else:
            violations.append(finding)
        print(f"{finding.path}:{finding.line}: {finding.rule}: {finding.message}")

    stale = [e for e in entries if not e.used]
    for entry in stale:
        spec = entry.path if entry.match is None else f"{entry.path}:{entry.match}"
        print(
            f"{allowlist}:{entry.lineno}: stale-allowlist: "
            f"{entry.rule} {spec} matches nothing"
        )

    errors = sum(1 for f in violations if f.severity == "error")
    warnings = sum(1 for f in violations if f.severity == "warning")
    summary = (
        f"{len(violations)} violation(s): {errors} error, "
        f"{warnings} warning, {allowlisted} allowlisted"
    )
    if stale:
        noun = "entry" if len(stale) == 1 else "entries"
        summary += f", {len(stale)} stale allowlist {noun}"
    print(summary)
    if info_count:
        print(f"{info_count} info finding(s)")

    if violations or stale:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
