#!/usr/bin/env python3
"""Foreground-service-type audit (issue #2). Stdlib only.

Usage:
  python3 scripts/check_foreground_service_types.py [--root .] [--json]

Scans every ``AndroidManifest.xml`` under the root for ``<service>``
entries and their ``android:foregroundServiceType`` sets, then scans
Kotlin sources under ``app/src/main/java`` and ``shell*/src/main/java``
(skipping ``build/``) for ``startForeground`` /
``ServiceCompat.startForeground`` / ``startForegroundService`` call
sites.

Rules (severity):
  fgs-type-undeclared (error)
    A startForeground call whose resolvable type mask contains a type
    the owning service does not declare in the manifest. A mask is
    resolvable from a literal union (``A or B``), an in-file
    constant/val reference, or a variable assigned a literal union /
    if-expression in the same file. Unknown types are resolved by
    reading the initializer of the nearest preceding declaration in the
    same file.
  fgs-type-zero (error)
    A startForeground call passing the literal type ``0``. Entries in
    ``ZERO_TYPE_ALLOWLIST`` (each with a mandatory reason) suppress
    this; the allowlist lives in code so every suppression is
    reviewable in the diff. An entry is stale only when its file was
    scanned and no site matched.
  fgs-type-unresolved (warning)
    A startForeground type expression that cannot be resolved in the
    same file (e.g. a parameter or a cross-file property), or a manifest
    type token the checker does not understand. Reported, never a
    crash.
  fgs-service-unresolved (warning)
    A call site whose owning service cannot be matched to a manifest
    ``<service>`` entry.

The owning service comes from the receiver (``this``/implicit ->
enclosing class; ``service`` -> its in-file declaration chain) or, for
``ServiceCompat.startForeground``, from the first argument. The legacy
two-argument startForeground overload and
``FOREGROUND_SERVICE_TYPE_MANIFEST`` inherit the manifest types and are
not flagged. ``startForegroundService(intent)`` carries no type
argument; it is scanned for completeness but cannot produce a type
finding (the type is supplied by the service's later startForeground
call, which is audited when its source is in scope).

Output: ``path:line: RULE: message`` per finding, then a summary
``N violation(s): X error, Y warning, Z allowlisted`` (plus a stale
count when nonzero). With ``--json`` the same data is printed as
``{"findings": [...], "allowlisted": [...], "stale_allowlist": [...],
"summary": {...}}``.

Exit codes: 0 = no non-allowlisted error/warning findings and no stale
allowlist entries; 1 = findings or stale entries; 2 = usage/IO error
(missing root, no manifest, no Kotlin sources, unreadable/unparsable
input). Exit 2 is never a fake pass.
"""

import argparse
import bisect
import json
import re
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
MANIFEST_UNKNOWN = "<unknown-manifest-type>"

RULE_SEVERITY = {
    "fgs-type-undeclared": "error",
    "fgs-type-zero": "error",
    "fgs-type-unresolved": "warning",
    "fgs-service-unresolved": "warning",
}


@dataclass(frozen=True)
class ZeroAllowEntry:
    path: str
    match: str
    reason: str


# A zero type is only legal where the platform has no FGS types: below
# Android 14. The allowlisted sites are SipForegroundService's
# conditional-mask calls: the idle ones pass 0 in the else branch of
# ``Build.VERSION.SDK_INT >= UPSIDE_DOWN_CAKE``, and the ongoing-call site
# only trips the zero-branch detector on a dead ``?: 0`` elvis (it passes
# its real mask below 34 too); the API 34+ branches pass an explicit type
# (and are audited by fgs-type-undeclared).
ZERO_TYPE_ALLOWLIST = (
    ZeroAllowEntry(
        path=(
            "app/src/main/java/org/evensteven/phone/service/"
            "SipForegroundService.kt"
        ),
        match=(
            "ServiceCompat.startForeground(this, STATUS_NOTIFICATION_ID, "
            "statusNotif, fgsType)"
        ),
        reason=(
            "pre-API-34 conditional zero on the onCreate registration path: "
            "fgsType comes from FgsTypePolicy.stateMask (REGISTRATION_IDLE) "
            "only in the UPSIDE_DOWN_CAKE branch and is literal 0 on the "
            "else/elvis branches, where foreground service types do not "
            "exist below Android 14, so 0 is the only valid type."
        ),
    ),
    ZeroAllowEntry(
        path=(
            "app/src/main/java/org/evensteven/phone/service/"
            "SipForegroundService.kt"
        ),
        match=(
            "ONGOING_FOREGROUND_NOTIFICATION_ID, callStyleNotif, fgsType"
        ),
        reason=(
            "zero-branch elvis only, never literal 0 at runtime: fgsType is "
            "FgsTypePolicy.stateMask (ACTIVE_AUDIO/ACTIVE_VIDEO) whose `?: 0` "
            "elvis is dead for active states (stateMask returns null only "
            "for RINGING, which this site never passes); below Android 14 "
            "the call carries the real policy mask — foreground service "
            "types exist since API 29 and the camera and microphone types "
            "count since Android 11 — so the allowlisted zero branch never "
            "materialises; the API 34+ policy masks (PHONE_CALL / "
            "PHONE_CALL|CAMERA) are audited via the policy recognizer below."
        ),
    ),
    ZeroAllowEntry(
        path=(
            "app/src/main/java/org/evensteven/phone/service/"
            "SipForegroundService.kt"
        ),
        match=(
            "ServiceCompat.startForeground(service, STATUS_NOTIFICATION_ID, "
            "statusNotif, fgsType)"
        ),
        reason=(
            "pre-API-34 conditional zero on the clearCallNotification "
            "restore path: fgsType comes from FgsTypePolicy.stateMask "
            "(TEARDOWN_RESTORE) only in the UPSIDE_DOWN_CAKE branch and is "
            "literal 0 on the else/elvis branches (types do not exist below "
            "Android 14)."
        ),
    ),
)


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


class UsageError(Exception):
    pass


# ---------------------------------------------------------------------------
# Kotlin masking / structure
# ---------------------------------------------------------------------------

def mask_kotlin(text):
    """Blank out comments, string and char literals (keeping newlines).

    Same approach as check_a11y.py: the result has the same length as
    ``text`` so offsets and line numbers map onto the original source.
    Kotlin block comments nest; template strings are blanked whole.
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
            # Char literal only when a closing quote is nearby; otherwise
            # treat the apostrophe as ordinary code text.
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


def normalize(text):
    return " ".join(text.split())


def split_args(masked, open_paren, close_paren):
    """Top-level comma split of a call's argument list."""
    args = []
    depth = 0
    start = open_paren + 1
    for i in range(open_paren + 1, close_paren):
        ch = masked[i]
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            depth -= 1
        elif ch == "," and depth == 0:
            args.append(masked[start:i])
            start = i + 1
    tail = masked[start:close_paren]
    if tail.strip():
        args.append(tail)
    return [a.strip() for a in args]


CONTINUATION = ("or", "|", "+", ",", "=", "&&", "||", "?:")


def expression_end(text, start):
    """End offset of an initializer starting at ``start``.

    Stops at a newline/semicolon at bracket depth 0, unless the line ends
    with a binary operator (then the expression continues).
    """
    depth = 0
    i = start
    while i < len(text):
        ch = text[i]
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            if depth == 0:
                break
            depth -= 1
        elif depth == 0 and ch == "\n":
            current = text[start:i].rstrip()
            if current.endswith(CONTINUATION):
                i += 1
                continue
            break
        elif depth == 0 and ch == ";":
            break
        i += 1
    return i


DECL_RE = re.compile(
    r"\b(?:const\s+)?(?:val|var)\s+([A-Za-z_]\w*)"
    r"\s*(?::\s*([\w.]+(?:\?)?))?\s*="
)


@dataclass
class Decl:
    name: str
    type_name: str
    init_start: int
    init_end: int
    pos: int


def collect_declarations(masked):
    decls = []
    for m in DECL_RE.finditer(masked):
        end = expression_end(masked, m.end())
        decls.append(Decl(m.group(1), m.group(2), m.end(), end, m.start()))
    return decls


def nearest_decl(name, pos, decls):
    best = None
    for decl in decls:
        if decl.name == name and decl.pos < pos:
            if best is None or decl.pos > best.pos:
                best = decl
    return best


CLASS_DECL_RE = re.compile(r"\b(?:class|object)\s+([A-Za-z_]\w*)")


def collect_classes(masked, match):
    """(simple name, start, end) spans for named class/object bodies."""
    spans = []
    for m in CLASS_DECL_RE.finditer(masked):
        j = m.end()
        limit = min(len(masked), m.end() + 2000)
        while j < limit and masked[j] not in "{;":
            j += 1
        if j < len(masked) and masked[j] == "{":
            spans.append((m.group(1), m.start(), match[j]))
    return spans


def enclosing_class(pos, spans):
    best = None
    for name, start, end in spans:
        if start <= pos <= end:
            if best is None or end - start < best[2] - best[1]:
                best = (name, start, end)
    return best[0] if best else None


def resolve_identifier_service(name, pos, masked, decls):
    """Follow in-file val/var declarations to a service class name.

    A qualified declared type or ``pkg.Type::class`` reference is returned
    package-qualified; simple names are left for the caller to qualify with
    the source file's package.
    """
    seen = set()
    current = name
    for _ in range(6):
        if current in seen:
            return None
        seen.add(current)
        decl = nearest_decl(current, pos, decls)
        if decl is None:
            return None
        if decl.type_name:
            type_name = re.sub(r"<.*$", "", decl.type_name.rstrip("?"))
            if type_name:
                return type_name
        init = masked[decl.init_start : decl.init_end].strip()
        m = re.fullmatch(r"([A-Za-z_]\w*)", init)
        if m:
            current = m.group(1)
            continue
        m = re.search(
            r"\b((?:[A-Za-z_]\w*\.)*[A-Za-z_]\w*)::class\b", init
        )
        if m:
            return m.group(1)
        return None
    return None


def resolve_service_expr(expr, pos, masked, decls):
    if expr is None:
        return None
    expr = expr.strip()
    if expr in ("", "this"):
        return None
    m = re.fullmatch(r"([A-Za-z_]\w*)", expr)
    if m:
        return resolve_identifier_service(m.group(1), pos, masked, decls)
    m = re.search(
        r"\b((?:[A-Za-z_]\w*\.)*[A-Za-z_]\w*)::class\b", expr
    )
    if m:
        return m.group(1)
    return None


# ---------------------------------------------------------------------------
# Foreground service type resolution
# ---------------------------------------------------------------------------

TYPE_CONST_RE = re.compile(r"\bFOREGROUND_SERVICE_TYPE_([A-Z0-9_]+)\b")

# Sentinel reason used internally when a compound type expression contains
# both foreground-service-type constants and a literal 0 branch (e.g.
# ``if (cond) FOREGROUND_SERVICE_TYPE_PHONE_CALL else 0``). The call site
# must be reported under fgs-type-zero, never as a clean literal type set.
ZERO_BRANCH_REASON = (
    "type expression mixes foreground service type constants with a literal "
    "0 branch"
)


def _has_literal_zero_branch(expr):
    """True when a compound expression contains a literal ``0`` value branch.

    Skips zeros that are comparison operands (``x == 0``, ``x >= 0``),
    ``when`` subject labels (``0 -> ...``), and call arguments (``foo(0)``),
    while accepting branch values after ``else``, ``->``, ``=``, ``:``,
    ``{``, ``;`` or an ``if`` condition.
    """
    for m in re.finditer(r"(?<![\w.])0(?![\w.])", expr):
        start, end = m.span()
        before = expr[:start].rstrip()
        after = expr[end:].lstrip()
        if after.startswith("->"):
            # ``when (x) { 0 -> ... }``: the zero is a subject, not a type.
            continue
        if before:
            if before.endswith("->"):
                return True
            if before.endswith(("==", "!=", ">=", "<=", ">", "<")):
                continue
            prev_char = before[-1]
            prev_word_match = re.search(r"([A-Za-z_]\w*)$", before)
            prev_word = prev_word_match.group(1) if prev_word_match else ""
            allowed = (
                prev_char in "{(;?:="
                or prev_char in ")}"
                or prev_word in ("else", "return", "then")
            )
            if prev_char == "(":
                prior = before[:-1].rstrip()
                prior_match = re.search(r"([A-Za-z_]\w*)$", prior)
                if prior_match and prior_match.group(1) not in (
                    "if",
                    "else",
                    "when",
                    "while",
                    "for",
                    "return",
                    "in",
                    "is",
                ):
                    # Looks like a function call argument, not a branch.
                    allowed = False
            if not allowed:
                continue
        return True
    return False


def strip_outer_parens(expr):
    expr = expr.strip()
    while expr.startswith("(") and expr.endswith(")"):
        depth = 0
        whole = True
        for i, ch in enumerate(expr):
            if ch == "(":
                depth += 1
            elif ch == ")":
                depth -= 1
                if depth == 0 and i != len(expr) - 1:
                    whole = False
                    break
        if not whole:
            break
        expr = expr[1:-1].strip()
    return expr


def split_top_level_or(expr):
    parts = []
    depth = 0
    last = 0
    i = 0
    while i < len(expr):
        ch = expr[i]
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            depth -= 1
        elif depth == 0 and expr[i : i + 2].lower() == "or":
            before = expr[i - 1] if i else " "
            after = expr[i + 2] if i + 2 < len(expr) else " "
            if not (before.isalnum() or before == "_") and not (
                after.isalnum() or after == "_"
            ):
                parts.append(expr[last:i].strip())
                i += 2
                last = i
                continue
        i += 1
    parts.append(expr[last:].strip())
    return [p for p in parts if p]


def resolve_type_expr(expr, pos, masked, decls, depth=0):
    """Return (type names, uses_manifest, unresolved_reason)."""
    expr = strip_outer_parens(expr)
    if not expr:
        return set(), False, "empty type expression"
    if depth > 6:
        return set(), False, "type expression nested too deeply"
    if re.fullmatch(r"0", expr):
        return set(), False, None
    if re.fullmatch(
        r"(?:ServiceInfo\.)?FOREGROUND_SERVICE_TYPE_MANIFEST", expr
    ):
        return set(), True, None
    parts = split_top_level_or(expr)
    if len(parts) > 1:
        types = set()
        uses_manifest = False
        reason = None
        zero_branch = False
        for part in parts:
            part_types, part_manifest, part_reason = resolve_type_expr(
                part, pos, masked, decls, depth + 1
            )
            if (
                strip_outer_parens(part) == "0"
                or part_reason == ZERO_BRANCH_REASON
            ):
                zero_branch = True
            types |= part_types
            uses_manifest = uses_manifest or part_manifest
            if (
                part_reason is not None
                and part_reason != ZERO_BRANCH_REASON
                and reason is None
            ):
                reason = part_reason
        if zero_branch and types:
            return set(), False, ZERO_BRANCH_REASON
        return types, uses_manifest, reason
    m = re.fullmatch(
        r"(?:ServiceInfo\.)?(FOREGROUND_SERVICE_TYPE_[A-Z0-9_]+)", expr
    )
    if m:
        return {m.group(1)}, False, None
    m = re.fullmatch(r"([A-Za-z_]\w*)", expr)
    if m:
        decl = nearest_decl(m.group(1), pos, decls)
        if decl is None:
            return set(), False, f"`{expr}` is not declared in this file"
        init = masked[decl.init_start : decl.init_end].strip()
        return resolve_type_expr(init, decl.pos, masked, decls, depth + 1)
    if "FgsTypePolicy.stateMask" in expr:
        # Pure cross-file policy (issue #2): FgsTypePolicy.stateMask can only
        # return SPECIAL_USE (idle registration),
        # PHONE_CALL, PHONE_CALL|CAMERA, or null for RINGING (callers
        # must not pass the ringing null to startForeground; the call-site
        # guard/elvis turns absent masks into the pre-API-34 literal 0).
        # The conservative superset is SPECIAL_USE|PHONE_CALL|CAMERA, audited
        # like a compound expression; a literal 0 / elvis branch makes the
        # site a zero site for the allowlist instead.
        if _has_literal_zero_branch(expr):
            return set(), False, ZERO_BRANCH_REASON
        return {
            "FOREGROUND_SERVICE_TYPE_SPECIAL_USE",
            "FOREGROUND_SERVICE_TYPE_PHONE_CALL",
            "FOREGROUND_SERVICE_TYPE_CAMERA",
        }, False, None
    consts = TYPE_CONST_RE.findall(expr)
    if consts:
        if _has_literal_zero_branch(expr):
            return set(), False, ZERO_BRANCH_REASON
        # if/when/other compound expression: every constant mentioned is a
        # possible member of the mask, which is conservative (over-approx).
        return {"FOREGROUND_SERVICE_TYPE_" + c for c in consts}, False, None
    return set(), False, f"cannot resolve type expression `{normalize(expr)}`"


# ---------------------------------------------------------------------------
# Manifest
# ---------------------------------------------------------------------------

def manifest_type_constant(token):
    if token.isdigit():
        return MANIFEST_UNKNOWN
    snake = re.sub(r"(?<=[a-z0-9])(?=[A-Z])", "_", token).upper()
    return "FOREGROUND_SERVICE_TYPE_" + snake


def discover_manifests(root):
    manifests = []
    for path in sorted(root.rglob("AndroidManifest.xml")):
        if "build" in path.relative_to(root).parts:
            continue
        manifests.append(path)
    return manifests


def manifest_service_fqn(name, package_name):
    """Resolve an AndroidManifest service name to its package-qualified name.

    Android treats a leading-dot name (or, when no package is declared, a
    bare name) as relative to the manifest package. If the manifest has no
    package attribute the relative name is kept as-is; call-site lookup
    then treats it as unqualified for the unambiguous simple-name fallback.
    """
    if name.startswith("."):
        return package_name + name if package_name else name
    if "." not in name:
        return f"{package_name}.{name}" if package_name else name
    return name


def is_qualified_service_name(name):
    """True when a manifest key is a package-qualified class name."""
    return "." in name and not name.startswith(".")


def parse_manifest(path):
    try:
        tree = ET.parse(path)
    except (OSError, ET.ParseError) as exc:
        raise UsageError(f"unreadable manifest {path}: {exc}")
    root = tree.getroot()
    package_name = (root.get("package") or "").strip()
    # Manifest map is keyed by fully-qualified service name only so two
    # services sharing a simple class name in different packages cannot
    # collide. Relative names without a manifest package stay relative
    # and are exposed only through the unambiguous simple-name fallback.
    services = {}
    for svc in root.iter("service"):
        name = svc.get(ANDROID_NS + "name")
        if not name:
            continue
        fqn = manifest_service_fqn(name, package_name)
        raw = svc.get(ANDROID_NS + "foregroundServiceType")
        declared = set()
        if raw:
            for token in raw.split("|"):
                token = token.strip()
                if token:
                    declared.add(manifest_type_constant(token))
        services.setdefault(fqn, set()).update(declared)
    return services


# ---------------------------------------------------------------------------
# Kotlin call sites
# ---------------------------------------------------------------------------

CALL_RE = re.compile(
    r"(?:(?P<recv>[A-Za-z_][\w.]*)\s*\.\s*)?"
    r"(?P<name>startForegroundService|startForeground)\s*\("
)


class FileChecker:
    def __init__(self, rel_path, masked, services):
        self.rel_path = rel_path
        self.masked = masked
        self.services = services
        pkg_match = re.search(
            r"(?m)^\s*package\s+([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*)",
            masked,
        )
        self.package = pkg_match.group(1) if pkg_match else None
        # Manifest keys are FQNs. This secondary index is only used by the
        # unambiguous simple-name fallback for call sites/files that cannot
        # be package-resolved from packet contents.
        self.simple_services = {}
        for fqn in services:
            simple = fqn.rsplit(".", 1)[-1]
            self.simple_services.setdefault(simple, set()).add(fqn)
        self.match = bracket_matches(masked)
        self.line_starts = [0] + [
            i + 1 for i, ch in enumerate(masked) if ch == "\n"
        ]
        self.decls = collect_declarations(masked)
        self.classes = collect_classes(masked, self.match)
        self.findings = []
        self.allowlisted = []
        self.used_allow = set()

    def resolve_manifest_service(self, raw):
        """Return (manifest key or display label, ambiguous candidates).

        Resolution rule:
        1. A package-qualified call-site class is looked up by exact FQN.
        2. A simple class name is qualified with the Kotlin file's package
           declaration and looked up by exact FQN.
        3. If the call site has no package, or the manifest entry was a
           relative name without a manifest package attribute, fall back to
           the simple name ONLY when exactly one manifest service has that
           simple name. Multiple candidates are reported as unresolved
           instead of guessing.
        """
        raw = raw.strip()
        if "." in raw and not raw.startswith("."):
            qualified = raw
            simple = raw.rsplit(".", 1)[-1]
        else:
            simple = raw.rsplit(".", 1)[-1]
            qualified = f"{self.package}.{simple}" if self.package else None
        label = qualified or simple
        if qualified and qualified in self.services:
            return qualified, None
        candidates = self.simple_services.get(simple, set())
        if qualified:
            if len(candidates) == 1:
                only = next(iter(candidates))
                if not is_qualified_service_name(only):
                    # Relative manifest name we could not expand (no
                    # manifest package attribute): unambiguous fallback.
                    return only, None
            elif len(candidates) > 1:
                return None, sorted(candidates)
            return label, None
        if len(candidates) == 1:
            return next(iter(candidates)), None
        if len(candidates) > 1:
            return None, sorted(candidates)
        return label, None

    def line_of(self, pos):
        return bisect.bisect_right(self.line_starts, pos)

    def add(self, rule, pos, message, match_text):
        self.findings.append(
            Finding(self.rel_path, self.line_of(pos), rule, message, match_text)
        )

    def match_allowlist(self, call_text):
        for index, entry in enumerate(ZERO_TYPE_ALLOWLIST):
            if entry.path == self.rel_path and entry.match in call_text:
                self.used_allow.add(index)
                return entry
        return None

    def report_zero_type(self, pos, service, call_text):
        finding = Finding(
            self.rel_path,
            self.line_of(pos),
            "fgs-type-zero",
            f"startForeground passes literal type 0 for {service}",
            call_text,
        )
        entry = self.match_allowlist(call_text)
        if entry is not None:
            self.allowlisted.append((finding, entry))
        else:
            self.findings.append(finding)

    def audit_call(self, m):
        name = m.group("name")
        opening = m.end() - 1
        close = self.match[opening]
        pos = m.start()
        call_text = normalize(self.masked[pos : close + 1])
        if name == "startForegroundService":
            # No type argument at this site; the type arrives in the
            # service's later startForeground call.
            return
        args = split_args(self.masked, opening, close)
        receiver = m.group("recv")
        receiver_tail = receiver.split(".")[-1] if receiver else None
        if receiver_tail == "ServiceCompat":
            service_expr = args[0] if args else None
            type_expr = args[3] if len(args) > 3 else None
        else:
            service_expr = receiver
            type_expr = args[2] if len(args) > 2 else None
        if type_expr is None:
            # Legacy 2-arg overload: inherits the manifest types.
            return
        service_raw = resolve_service_expr(
            service_expr, pos, self.masked, self.decls
        )
        if service_raw is None:
            service_raw = enclosing_class(pos, self.classes)
        if service_raw is None:
            self.add(
                "fgs-service-unresolved",
                pos,
                f"cannot match call site to a manifest <service>: {call_text}",
                call_text,
            )
            return
        service, ambiguous = self.resolve_manifest_service(service_raw)
        if ambiguous is not None:
            self.add(
                "fgs-service-unresolved",
                pos,
                f"cannot match call site to a manifest <service>: "
                f"`{service_raw}` is ambiguous across "
                f"{', '.join(ambiguous)}",
                call_text,
            )
            return
        if normalize(type_expr) == "0":
            self.report_zero_type(pos, service, call_text)
            return
        types, uses_manifest, reason = resolve_type_expr(
            type_expr, pos, self.masked, self.decls
        )
        if reason == ZERO_BRANCH_REASON:
            self.report_zero_type(pos, service, call_text)
            return
        if reason is not None:
            self.add(
                "fgs-type-unresolved",
                pos,
                f"startForeground type for {service}: {reason}",
                call_text,
            )
            return
        if uses_manifest:
            return
        if not types:
            # Resolved to 0 through a constant/variable; the zero rule is
            # literal-only by design.
            return
        declared = self.services.get(service)
        if declared is None:
            self.add(
                "fgs-service-unresolved",
                pos,
                f"service {service} is not declared in any AndroidManifest.xml",
                call_text,
            )
            return
        if MANIFEST_UNKNOWN in declared:
            self.add(
                "fgs-type-unresolved",
                pos,
                f"manifest foregroundServiceType for {service} uses an "
                f"unsupported token",
                call_text,
            )
            return
        missing = types - declared
        if missing:
            declared_text = ", ".join(sorted(declared)) or "none"
            self.add(
                "fgs-type-undeclared",
                pos,
                f"startForeground type(s) {', '.join(sorted(missing))} not "
                f"declared for {service} (declared: {declared_text})",
                call_text,
            )

    def run(self):
        for m in CALL_RE.finditer(self.masked):
            self.audit_call(m)
        return self.findings


def discover_kotlin(root):
    bases = []
    app_java = root / "app" / "src" / "main" / "java"
    if app_java.is_dir():
        bases.append(app_java)
    for child in sorted(root.glob("shell*")):
        java = child / "src" / "main" / "java"
        if java.is_dir():
            bases.append(java)
    files = set()
    for base in bases:
        for path in base.rglob("*.kt"):
            if "build" in path.relative_to(root).parts:
                continue
            files.add(path)
    return sorted(files)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--root", default=".", help="repository root")
    ap.add_argument(
        "--json", action="store_true", help="machine-readable output"
    )
    args = ap.parse_args(argv)

    root = Path(args.root)
    if not root.is_dir():
        print(
            f"check_foreground_service_types: error: missing root {root}",
            file=sys.stderr,
        )
        return 2

    manifests = discover_manifests(root)
    if not manifests:
        print(
            "check_foreground_service_types: error: no AndroidManifest.xml "
            f"found under {root}",
            file=sys.stderr,
        )
        return 2
    services = {}
    for path in manifests:
        try:
            parsed = parse_manifest(path)
        except UsageError as exc:
            print(
                f"check_foreground_service_types: error: {exc}",
                file=sys.stderr,
            )
            return 2
        # Merge rule: every AndroidManifest.xml contributes to the same
        # per-FQN map by union. A foreground service type declared for a
        # service in ANY manifest counts as declared (never overwrite a
        # previous manifest's set).
        for name, declared in parsed.items():
            services.setdefault(name, set()).update(declared)

    files = discover_kotlin(root)
    if not files:
        print(
            "check_foreground_service_types: error: no Kotlin files found "
            f"under {root}/app/src/main/java or {root}/shell*/src/main/java",
            file=sys.stderr,
        )
        return 2

    findings = []
    allowlisted = []
    used_allow = set()
    for path in files:
        rel = path.relative_to(root).as_posix()
        try:
            text = path.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError) as exc:
            print(
                f"check_foreground_service_types: error: unreadable source "
                f"{rel}: {exc}",
                file=sys.stderr,
            )
            return 2
        try:
            checker = FileChecker(rel, mask_kotlin(text), services)
            findings.extend(checker.run())
        except ValueError as exc:
            print(
                f"check_foreground_service_types: error: unparsable source "
                f"{rel}: {exc}",
                file=sys.stderr,
            )
            return 2
        allowlisted.extend(checker.allowlisted)
        used_allow |= checker.used_allow

    findings.sort(key=lambda f: (f.path, f.line, f.rule))

    scanned = {p.relative_to(root).as_posix() for p in files}
    stale = [
        (index, entry)
        for index, entry in enumerate(ZERO_TYPE_ALLOWLIST)
        if index not in used_allow and entry.path in scanned
    ]

    errors = sum(1 for f in findings if f.severity == "error")
    warnings = sum(1 for f in findings if f.severity == "warning")
    summary = (
        f"{len(findings)} violation(s): {errors} error, "
        f"{warnings} warning, {len(allowlisted)} allowlisted"
    )
    if stale:
        noun = "entry" if len(stale) == 1 else "entries"
        summary += f", {len(stale)} stale allowlist {noun}"

    if args.json:
        payload = {
            "findings": [
                {
                    "path": f.path,
                    "line": f.line,
                    "rule": f.rule,
                    "severity": f.severity,
                    "message": f.message,
                }
                for f in findings
            ],
            "allowlisted": [
                {
                    "path": f.path,
                    "line": f.line,
                    "rule": f.rule,
                    "match": entry.match,
                    "reason": entry.reason,
                }
                for f, entry in allowlisted
            ],
            "stale_allowlist": [
                {
                    "path": entry.path,
                    "match": entry.match,
                    "reason": entry.reason,
                }
                for _, entry in stale
            ],
            "summary": {
                "violations": len(findings),
                "errors": errors,
                "warnings": warnings,
                "allowlisted": len(allowlisted),
                "stale_allowlist": len(stale),
            },
        }
        print(json.dumps(payload, indent=2, sort_keys=True))
    else:
        for finding in findings:
            print(
                f"{finding.path}:{finding.line}: {finding.rule}: "
                f"{finding.message}"
            )
        for index, entry in stale:
            print(
                f"check_foreground_service_types.py:ZERO_TYPE_ALLOWLIST"
                f"[{index}]: stale-allowlist: {entry.path}:{entry.match} "
                f"matches nothing"
            )
        print(summary)

    if findings or stale:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
