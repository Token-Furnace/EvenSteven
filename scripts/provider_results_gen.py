#!/usr/bin/env python3
"""Generate docs/provider-results/voipms.md from the provider-results JSON.

Usage:
  python3 scripts/provider_results_gen.py [--root .] [--input PATH]
      [--output PATH] [--as-of YYYY-MM-DD] [--include-unpublished] [--check]

Single source: docs/provider-results/provider-results.json (schemaVersion 1,
see that file). The app asset copy app/src/main/assets/provider_results.json
must stay byte-identical to it (guarded by
scripts/test_provider_results_gen.py, which CI already discovers); after a
data-only row edit, refresh it with:
  cp docs/provider-results/provider-results.json \\
     app/src/main/assets/provider_results.json

Output is deterministic: rows sort by (provider, section, id), no wall-clock
timestamps are emitted, and the stale ("not recently tested") reference date
is --as-of when given, otherwise the latest lastTested in the published rows
(so old data never turns stale without an explicit reference date -- that is
by design: CI that expects wall-clock staleness must pass
--as-of "$(date +%F)"; the default keeps reruns byte-stable).
Section anchors are scoped per provider: a kind shared by two real providers
renders as "Audio (<provider>)" so slugs never collide; fixture providers
render after the real ones with plain headings and are excluded from the
public anchor map (validated against their own fixture-only page).

Only rows with publish=true are emitted unless --include-unpublished is
given (the fixture rows shipped in this slice are publish=false and are
never published by default). evidencePath is never rendered. carrier is
always rendered as the generic phrase. Provider message ids are rendered
only when their mayPublish mark is true. plainTextStatus is optional:
when a published row's plain text wording is INTERIM the generator renders
a "Wording:" flag line next to it, so draft wording is never published
unmarked; final wording rows omit the field and render no flag.

Fail-closed sanitization runs before any write. Covered patterns, in every
publishable field and in the rendered page: an unmarked 10+ digit run (or
longer / formatted phone-shaped run), an IPv4 literal, a lab/internal host
(dotted lab/internal/intranet labels, private-suffix hosts, single-label
lab/internal hostnames such as labbox or internalgw), an e-mail address, a
labelled account id (acct-7788 / account7788 shape: label + optional
separator + 4-8 digits), a URL, or a token/secret assignment aborts with
exit 1 and writes nothing. NOT covered, by design: personal names (Alice)
- names need a separate PII review gate, not a regex; bare 4-8 digit runs
without an id label (message ids follow their own mayPublish rule); bare
marker words (lab, internal) that are not hostnames; public provider
domains (voip.ms) which the page must keep.

Exit codes: 0 ok, 1 validation/sanitization/--check mismatch, 2 usage/IO.
"""

import argparse
import datetime as dt
import html
import json
import re
import sys
import unicodedata
from pathlib import Path

SCHEMA_VERSION = 1
DEFAULT_INPUT = "docs/provider-results/provider-results.json"
DEFAULT_OUTPUT = "docs/provider-results/voipms.md"
PAGE_TITLE = "Provider results"
GENERIC_CARRIER = "a Canadian mobile carrier"
STALE_DAYS = 90

TIERS = ("works", "unreliable", "fails", "inconclusive")
# attachmentType is the content-detected family, not a file extension.
ATTACHMENT_TYPES = ("audio", "video", "image", "text", "other")
SECTION_TITLES = {
    "audio": "Audio",
    "video": "Video",
    "image": "Images",
    "text": "Text",
    "other": "Other",
}
ALLOWED_PLACEHOLDERS = {
    "provider", "route", "attachmentType", "size", "tier", "attempts",
    "arrived", "firstDate", "lastTested", "status", "carrier",
}

REQUIRED_FIELDS = (
    "id", "provider", "route", "attachmentType", "size",
    "attempts", "arrived", "firstDate", "lastTested", "statusesSeen",
    "messageIds", "carrier", "evidencePath", "resultsPageAnchor",
    "triggerWhen", "fallbackNote", "supportMessageTemplate",
    "plainText", "exactWords", "publish",
)
# The tier is never typed by hand (spec L50): it is computed from the row's
# counts. A row that still carries a hand-typed "tier" is rejected.
FORBIDDEN_FIELDS = ("tier",)
# plainTextStatus is OPTIONAL (absent rows are final wording): when present it
# qualifies the row's plainText wording, and an INTERIM status renders the
# flag line so draft wording is never published unmarked.
OPTIONAL_FIELDS = ("plainTextStatus", "evidenceRef")
STRING_FIELDS = (
    "id", "provider", "route", "attachmentType", "resultsPageAnchor",
)
NULLABLE_STRING_FIELDS = (
    "carrier", "evidencePath", "triggerWhen", "fallbackNote",
    "supportMessageTemplate", "plainText",
)
LIST_FIELDS = ("statusesSeen", "exactWords")

ID_RE = re.compile(r"^[a-z][a-z0-9._-]*$")
DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
PLACEHOLDER_RE = re.compile(r"\{\{\s*([A-Za-z0-9_]+)\s*\}\}")
# Contiguous digit runs of 10+ (covers the required 10-11 case and longer).
DIGITS_RE = re.compile(r"(?<!\d)\d{10,}(?!\d)")
# Bare 6-9 digit runs outside the marked message-id exemptions: unlabelled
# account ids / provider ids under 10 digits (messageIds values follow the
# message-id mayPublish rule and are exempt from this pattern only).
BARE69_RE = re.compile(r"(?<!\d)\d{6,9}(?!\d)")
# Formatted phone-shaped runs: 10-11 digits spread over separators (space,
# NBSP, tab/newline, slash, underscore, dot, parens, dash); a letter after
# the run (extension) does not hide it. Count digits after stripping the
# separators: the span carries 10 or 11 digits.
PHONE_SEP = r"[\s\u00a0/_.()\-]*"
FORMATTED_PHONE_RE = re.compile(
    r"(?<!\d)\+?(?:\d" + PHONE_SEP + r"){9,10}\d(?!\d)")
IPV4_RE = re.compile(r"(?<!\d)(?:\d{1,3}\.){3}\d{1,3}(?!\d)")
# Basic IPv6 literal: at least two hex: groups, a hex:: short form, or a
# leading :: form. Any IPv6-shaped literal fails closed; single-colon
# times/ports (12:30, host:5060) are not IPv6-shaped.
IPV6_RE = re.compile(
    r"(?i)(?<![0-9A-Fa-f:])(?:[0-9A-Fa-f]{1,4}:){2,}[0-9A-Fa-f]{0,4}"
    r"|(?<![0-9A-Fa-f:])[0-9A-Fa-f]{1,4}::[0-9A-Fa-f]{0,4}"
    r"|(?<![0-9A-Fa-f:])::[0-9A-Fa-f]{0,4}(?![0-9A-Fa-f])")
LAB_HOST_RE = re.compile(
    r"(?i)(?:\blocalhost\b|\b[a-z0-9-]+\.(?:local|lan|internal|home|lab|intranet"
    r"|localdomain|corp|ts\.net)\b"
    r"|\b[a-z0-9-]*(?:lab|internal|intranet|tailnet)[a-z0-9-]*\.[a-z]{2,}\b)")
# Single-label internal host: one word carrying a lab/internal marker
# (labbox, internalgw). Common words that merely contain the marker
# (label, collaborate, ...) are excluded so ordinary copy stays clean.
LABWORD_RE = re.compile(
    r"(?i)(?<![A-Za-z0-9-])[a-z0-9-]*(?:lab|internal|intranet|sbc|pbx|gw|tailnet"
    r"|pve)[a-z0-9-]*(?![A-Za-z0-9-])")
# Naming hosts: vm-<digits> carriers / bare infra words.
VM_HOST_RE = re.compile(r"(?i)\bvm-\d+\b")
LABWORD_STOPWORDS = {
    "label", "labels", "labelled", "labelling", "labour", "labourer",
    "laboratory", "elaborate", "elaborated", "collaborate", "collaborates",
    "collaboration", "collaborative",
    # reviewer false positives: ordinary English carrying the marker substring
    "available", "unavailable", "labeled", "labeling", "labor", "labored",
    "internalize", "internalized", "dogwood", "sbcglobal", "internally",
    "pbxnsip",
    # bare marker words on their own are not hostnames; a host carries more
    # (labbox, internalgw) or sits in a dotted domain (LAB_HOST_RE)
    "lab", "internal", "intranet", "sbc", "pbx", "gw", "tailnet",
}
# E-mail address anywhere in publishable text (dotted domain or single label;
# single-label domains are rare but fail-closed catches them too).
EMAIL_RE = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9-]{2,}(?:\.[A-Za-z0-9-]+)*")
# Labelled account id: acct-7788 / account7788 / user 12345678 / login: 87654321
# / uid=123456 / acct 7788 shape (label + optional separator + 4-9 digits).
# Bare digit runs are the message-id rules' business, not this pattern's.
ACCOUNT_ID_RE = re.compile(
    r"(?i)(?<![A-Za-z0-9])(?:acct|account|user|login|uid|member|client|id)"
    r"[\s:_=-]{0,3}\d{4,9}(?![A-Za-z0-9])")
TOKEN_RE = re.compile(
    r"(?i)(?:\b(?:token|secret|password|passwd|api[_-]?key|authorization)\b\s*[:=]"
    r"|\bBearer\s+[A-Za-z0-9._~+/=-]{4,}"
    r"|\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\b"
    r"|(?<![A-Za-z0-9+=_-])[A-Za-z0-9+=_-]{36,}(?![A-Za-z0-9+=_-])"
    r"|(?<![A-Fa-f0-9])[A-Fa-f0-9]{32}(?![A-Fa-f0-9]))")
# Marked message ids must be a plain id shape (letters, digits, dot, hyphen,
# underscore; digits are allowed) so a smuggle channel cannot hide hosts,
# tokens, emails or phones inside a mayPublish=true value.
MARKED_ID_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
# keyword assignment without an equals sign: token/secret/password/api key
# word, then a nearby value that carries a digit or special (abc123).
TOKEN_NEARBY_RE = re.compile(
    r"(?i)\b(?:token|secret|password|passwd|api[ _-]?key)\b")
URL_RE = re.compile(r"(?i)(?<![A-Za-z0-9])[A-Za-z][A-Za-z0-9+.\-]{2,15}:(?=[^\s\d])")
WWW_RE = re.compile(r"(?i)\bwww\.[A-Za-z0-9-]+\.[A-Za-z]{2,}")
DOMAIN_PATH_RE = re.compile(
    r"(?i)\b(?:[A-Za-z0-9-]+\.)+[A-Za-z]{2,}/[A-Za-z0-9\-._~%!$&'()*+,;=:@]+")
SIP_URI_RE = re.compile(r"(?i)\bsip:[^\s<>\"']+")
MAILTO_RE = re.compile(r"(?i)\bmailto:")
SPOOF_MARKER_RE = re.compile(r"lab-not-published/")
CARRIER_LINE_RE = re.compile(r"(?i)(?<![A-Za-z])carrier\s*:")
CARRIER_BRANDS = (
    "telus", "rogers", "bell", "vodafone", "atnt", "verizon", "tmobile",
    "sprint", "koodo", "fido", "virgin", "chatr", "publicmobile", "sasktel",
    "videotron",
)
# Public provider domains the page must keep (docstring: NOT covered by design).
PUBLIC_HOSTS = ("voip.ms",)


def _public_host(matched):
    lowered = matched.lower()
    for host in PUBLIC_HOSTS:
        if (lowered == host or lowered.startswith(host + "/")
                or lowered.startswith("www." + host)
                or lowered.startswith("www." + host + "/")):
            return True
    return False


class GenError(ValueError):
    """Validation or sanitization failure (fail-closed, nothing written)."""


def github_slug(text):
    """GitHub-style heading anchor slug: lowercase, drop punctuation
    (keeping letters/digits/underscore/hyphen/space), spaces to hyphens."""
    slug = text.strip().lower()
    slug = re.sub(r"[^\w\s-]", "", slug, flags=re.UNICODE)
    slug = re.sub(r"\s", "-", slug)
    return slug


def heading_anchors(headings):
    """Anchors for headings in document order, GitHub duplicate-suffixed
    (github-slugger v2: on collision the original slug's counter increments
    and the suffix re-suffixes after an existing numeric tail)."""
    occurrences = {}
    anchors = []
    for heading in headings:
        original = github_slug(heading)
        result = original
        while result in occurrences:
            occurrences[original] = occurrences.get(original, 0) + 1
            result = "%s-%d" % (original, occurrences[original])
        occurrences[result] = 0
        anchors.append(result)
    return anchors


def _is_int(value):
    return type(value) is int  # bool is an int subclass; reject it here


def _parse_date(value, field, row_id):
    if not isinstance(value, str) or not DATE_RE.match(value):
        raise GenError("%s: %s must be YYYY-MM-DD, got %r" % (row_id, field, value))
    try:
        return dt.date.fromisoformat(value)
    except ValueError:
        raise GenError("%s: %s is not a real date: %r" % (row_id, field, value))


REFUSAL_MARKERS = ("488", "refused", "not acceptable")

def row_refusals(row):
    texts = list(row["statusesSeen"]) + list(row["exactWords"])
    lowered = [t.lower() for t in texts]
    return any(m in t for t in lowered for m in REFUSAL_MARKERS)

def compute_tier(row):
    """The verdict is computed from the row's counts (spec L50), never typed by
    hand: FAILS = 0 arrivals in >= 5 attempts on >= 2 different days (L47),
    same provider + route + type/size class; a row whose recorded refusals are
    cited by evidence (spec L57/L58, e.g. the 488 video legs) is FAILS by
    evidence with its counts stated honestly; mixed results UNRELIABLE (L48);
    every send arrived WORKS (L49); anything else INCONCLUSIVE."""
    attempts = row["attempts"]
    arrived = row["arrived"]
    if arrived == 0:
        first = dt.date.fromisoformat(row["firstDate"])
        last = dt.date.fromisoformat(row["lastTested"])
        days = (last - first).days + 1
        if attempts >= 5 and days >= 2:
            return "fails"
        if row.get("evidenceRef") and row_refusals(row):
            return "fails"
        return "inconclusive"
    if arrived == attempts:
        return "works"
    if 0 < arrived < attempts:
        return "unreliable"
    return "inconclusive"


def validate_rows(rows):
    """Validate every row (published or not); return parsed dates by id."""
    if not isinstance(rows, list):
        raise GenError("rows must be a list")
    seen_ids = set()
    dates = {}
    for index, row in enumerate(rows):
        where = "rows[%d]" % index
        if not isinstance(row, dict):
            raise GenError("%s: row must be an object" % where)
        row_id = row.get("id") if isinstance(row.get("id"), str) else where
        for field in REQUIRED_FIELDS:
            if field not in row:
                raise GenError("%s (%s): missing required field %r"
                               % (where, row_id, field))
        for field in OPTIONAL_FIELDS:
            if field in row and row[field] is not None:
                if not isinstance(row[field], str) or not row[field].strip():
                    raise GenError("%s (%s): optional field %r must be a "
                                   "non-empty string or null"
                                   % (where, row_id, field))
        for field in STRING_FIELDS:
            if not isinstance(row[field], str) or not row[field].strip():
                raise GenError("%s: %s must be a non-empty string" % (row_id, field))
        if not ID_RE.match(row["id"]):
            raise GenError("%s: id must match %s" % (row_id, ID_RE.pattern))
        if row["id"] in seen_ids:
            raise GenError("%s: duplicate id" % row_id)
        seen_ids.add(row["id"])
        for field in NULLABLE_STRING_FIELDS:
            if row[field] is not None and not isinstance(row[field], str):
                raise GenError("%s: %s must be a string or null" % (row_id, field))
        if row["attachmentType"] not in ATTACHMENT_TYPES:
            raise GenError("%s: attachmentType must be one of %s, got %r"
                           % (row_id, ATTACHMENT_TYPES, row["attachmentType"]))
        for field in FORBIDDEN_FIELDS:
            if field in row:
                raise GenError("%s: hand-typed %r rejected; the tier is "
                               "computed from the row's counts" % (row_id, field))
        for field in ("size", "attempts", "arrived"):
            value = row[field]
            if field == "size" and value is None and (
                    row.get("sizeMinBytes") is not None or row.get("sizeMaxBytes") is not None):
                continue  # size window row: exact bytes unknown, bounds carry the class
            if not _is_int(value) or value < 0:
                raise GenError("%s: %s must be a non-negative integer" % (row_id, field))
        if row["arrived"] > row["attempts"]:
            raise GenError("%s: arrived (%d) exceeds attempts (%d)"
                           % (row_id, row["arrived"], row["attempts"]))
        first = _parse_date(row["firstDate"], "firstDate", row_id)
        last = _parse_date(row["lastTested"], "lastTested", row_id)
        if last < first:
            raise GenError("%s: lastTested %s is before firstDate %s"
                           % (row_id, row["lastTested"], row["firstDate"]))
        dates[row_id] = (first, last)
        for field in LIST_FIELDS:
            value = row[field]
            if not isinstance(value, list) or not all(
                    isinstance(item, str) and item.strip() for item in value):
                raise GenError("%s: %s must be a list of non-empty strings"
                               % (row_id, field))
        if not isinstance(row["messageIds"], list):
            raise GenError("%s: messageIds must be a list" % row_id)
        for entry in row["messageIds"]:
            if (not isinstance(entry, dict)
                    or not isinstance(entry.get("value"), str)
                    or not entry["value"].strip()
                    or type(entry.get("mayPublish")) is not bool):
                raise GenError(
                    "%s: messageIds entries must be "
                    '{"value": str, "mayPublish": bool}' % row_id)
            if entry["mayPublish"] and not MARKED_ID_RE.match(entry["value"]):
                raise GenError(
                    "%s: marked message id %r must match %s"
                    % (row_id, entry["value"], MARKED_ID_RE.pattern))
        if type(row["publish"]) is not bool:
            raise GenError("%s: publish must be a boolean" % row_id)
        template = row["supportMessageTemplate"]
        if template:
            unknown = sorted(set(PLACEHOLDER_RE.findall(template))
                             - ALLOWED_PLACEHOLDERS)
            if unknown:
                raise GenError("%s: supportMessageTemplate has unknown "
                               "placeholder(s) %s (allowed: %s)"
                               % (row_id, unknown, sorted(ALLOWED_PLACEHOLDERS)))
            if "{{" in PLACEHOLDER_RE.sub("", template) or "}}" in \
                    PLACEHOLDER_RE.sub("", template):
                raise GenError("%s: supportMessageTemplate has a malformed "
                               "placeholder" % row_id)
    return dates


MARK_PLACEHOLDER = "\x00marked\x00"


def _normalize_text(text):
    """Decode HTML entities, drop invisible separators (ZWSP/SHY) and NFKC-fold
    before any pattern runs, so obfuscated digits/hosts surface as themselves."""
    cleaned = html.unescape(text)
    cleaned = cleaned.replace("\u200b", "").replace("\u00ad", "")
    return unicodedata.normalize("NFKC", cleaned)


def _exempt_exact(text, value):
    """Replace exact word-boundary occurrences of an allowed id VALUE with a
    placeholder (restored after validation: the copy is scanned only)."""
    if not value:
        return text
    pattern = re.compile(r"(?<![A-Za-z0-9._-])" + re.escape(value)
                         + r"(?![A-Za-z0-9._-])")
    return pattern.sub(MARK_PLACEHOLDER, text)


def _scan_text(text, where, allow=(), formatted_phone=True, digit_rules=True,
               bare69=True, account=True, brands=True, spoof=True):
    """Fail-closed leak scan over one publishable string.

    The text is normalized first (entities, invisibles, NFKC); allowed
    marked-id VALUES are then exempted as exact word-boundary spans only --
    never as a whole string -- and the remainder is scanned normally."""
    cleaned = _normalize_text(text)
    for value in allow:
        cleaned = _exempt_exact(cleaned, value)
    checks = []
    if digit_rules:
        checks.append(("10+ digit run", DIGITS_RE))
        if bare69:
            checks.append(("bare 6-9 digit run", BARE69_RE))
        if formatted_phone:
            checks.append(("formatted phone-shaped run", FORMATTED_PHONE_RE))
    checks += [("IPv4 address", IPV4_RE),
               ("IPv6 literal", IPV6_RE),
               ("lab/internal host", LAB_HOST_RE),
               ("single-label lab/internal host", LABWORD_RE),
               ("naming host", VM_HOST_RE),
               ("e-mail address", EMAIL_RE),
               ("SIP URI", SIP_URI_RE),
               ("mailto link", MAILTO_RE)]
    if account:
        checks.append(("labelled account id", ACCOUNT_ID_RE))
    checks += [("URL scheme", URL_RE),
               ("www host", WWW_RE),
               ("domain path", DOMAIN_PATH_RE),
               ("token/secret pattern", TOKEN_RE)]
    if spoof:
        checks += [("spoofed unpublished marker", SPOOF_MARKER_RE),
                   ("spoofed carrier line", CARRIER_LINE_RE)]
    for label, pattern in checks:
        for match in pattern.finditer(cleaned):
            token = match.group(0).strip().lower()
            if label == "single-label lab/internal host" and token in LABWORD_STOPWORDS:
                continue
            if label == "token/secret pattern" and re.fullmatch(
                    r"[a-z-]{36,}", match.group(0)):
                # ordinary lowercase hyphenated words, not a base64 blob
                continue
            if label in ("domain path", "www host") and _public_host(match.group(0)):
                continue
            raise GenError("sanitization: %s in %s: %r"
                           % (label, where, match.group(0)))
    _scan_token_nearby(cleaned, where)
    if brands:
        lowered = cleaned.lower()
        for brand in CARRIER_BRANDS:
            if brand in lowered:
                raise GenError("sanitization: carrier brand in %s: %r"
                               % (where, brand))


def _scan_token_nearby(cleaned, where):
    """keyword token/secret/password/api key word then a nearby value that
    carries a digit or special (token is abc123)."""
    specials = set("0123456789+/=_~")
    for match in TOKEN_NEARBY_RE.finditer(cleaned):
        window = cleaned[match.end():match.end() + 32]
        for value in re.findall(r"[A-Za-z0-9._~+/=-]{4,}", window):
            if len(value) >= 16 or any(ch in specials for ch in value):
                raise GenError("sanitization: token/secret nearby value in %s: %r"
                               % (where, value))


def sanitize_rows(rows):
    """Scan every publishable field of every row, plus evidencePath
    format (never rendered, but it lives in the public JSON too).
    Marked message ids are allowed only inside their own rendering; their
    exact id VALUEs are exempted as exact word-boundary spans wherever the
    row's fields are scanned, never as a whole string."""
    for row in rows:
        row_id = row["id"]
        marked = [e["value"] for e in row["messageIds"] if e["mayPublish"]]
        allow = tuple(marked)

        def scan(text, where, **kw):
            _scan_text(text, where, allow=allow, **kw)
            inline = _inline(text)
            if inline != text:
                _scan_text(inline, where + "(_inline)", allow=allow, **kw)

        for field in STRING_FIELDS + LIST_FIELDS:
            value = row[field]
            texts = value if isinstance(value, list) else [value]
            for text in texts:
                scan(text, "%s.%s" % (row_id, field))
        for field in ("triggerWhen", "fallbackNote",
                      "supportMessageTemplate", "plainText"):
            if row[field]:
                scan(row[field], "%s.%s" % (row_id, field))
        for field in OPTIONAL_FIELDS:
            value = row.get(field)
            if value:
                scan(value, "%s.%s" % (row_id, field))
        # carrier is substituted with the generic phrase, but a carrier
        # string carrying a leak pattern still fails closed here via the
        # generic scans below (a plain carrier *name* is substituted).
        if row["carrier"]:
            _scan_text(row["carrier"], "%s.carrier" % row_id,
                       brands=False, spoof=False)
        for entry in row["messageIds"]:
            if not entry["mayPublish"]:
                # messageIds values follow the message-id mayPublish rule;
                # bare 6-9 digit ids inside them are the id itself, not an
                # unlabelled account id, so BARE69 is exempt here only.
                _scan_text(entry["value"], "%s.messageIds(unmarked)" % row_id,
                           bare69=False)
            else:
                # Marked ids may be digit-run-shaped by design; every other
                # pattern still scans the value itself fail-closed.
                _scan_text(entry["value"], "%s.messageIds(marked)" % row_id,
                           digit_rules=False, account=False, allow=(),
                           brands=False, spoof=False)
        evidence = row["evidencePath"]
        if evidence:
            # The lab-not-published/ prefix is the sanctioned marker for
            # unpublished evidence; scan the remainder of the path.
            stripped = re.sub(r"^lab-not-published/", "", evidence)
            _scan_text(stripped, "%s.evidencePath" % row_id, allow=(),
                       brands=False, spoof=False)


def _inline(text):
    """Single-line rendering of a free-text field (exact words keep their
    wording; whitespace runs collapse, backticks are removed so the
    code-span wrapping below cannot break out)."""
    return re.sub(r"\s+", " ", text.replace("`", "'")).strip()


def _code_span(text):
    return "`%s`" % _inline(text)


def _marked_message_ids(row):
    return [e["value"] for e in row["messageIds"] if e["mayPublish"]]


def _provider_order(published, all_rows):
    """Render order: real providers first (alphabetical), then fixture
    providers (publish=false-only) so fixtures never shift real anchors."""
    provs = sorted({r["provider"] for r in published},
                   key=lambda p: (p.lower(), p))
    fixture = {p for p in provs
               if all(not x["publish"] for x in all_rows if x["provider"] == p)}
    real = [p for p in provs if p not in fixture]
    return real + sorted(fixture, key=lambda p: (p.lower(), p))


def section_plan(published, all_rows):
    """Render order, real providers, shared kinds and per-section titles.

    Anchors are scoped per provider: a section kind shared by more than one
    real provider renders as 'Audio (<provider>)' so its GitHub slug carries
    the provider prefix (audio-voipms) and never collides document-wide.
    Fixture providers are excluded from the public anchor map: they render
    after the real providers with plain headings and never shift a real
    provider's anchor (a fixture-only page keeps the plain slugs, so fixture
    rows stay consistent in both include modes).
    """
    providers = _provider_order(published, all_rows)
    real = [p for p in providers
            if any(x["publish"] for x in all_rows if x["provider"] == p)]
    shared = {kind for kind in ATTACHMENT_TYPES
              if sum(1 for p in real
                     if any(r["provider"] == p and r["attachmentType"] == kind
                            for r in published)) > 1}
    titles = {}
    for provider in providers:
        for kind in ATTACHMENT_TYPES:
            if any(r["provider"] == provider and r["attachmentType"] == kind
                   for r in published):
                title = SECTION_TITLES[kind]
                if provider in real and kind in shared:
                    title = "%s (%s)" % (title, provider)
                titles[(provider, kind)] = title
    return providers, real, shared, titles


def section_anchor_map(published, all_rows):
    """(provider, attachmentType) -> GitHub anchor, in render order."""
    providers, real, shared, titles = section_plan(published, all_rows)
    headings = [PAGE_TITLE]
    keys = []
    for provider in providers:
        headings.append(provider)
        keys.append(("provider", provider))
        for kind in ATTACHMENT_TYPES:
            if (provider, kind) in titles:
                headings.append(titles[(provider, kind)])
                keys.append(("section", provider, kind))
    anchors = heading_anchors(headings)
    # anchors[0] is the page title; the remaining anchors align with keys.
    return {key: anchor for key, anchor in zip(keys, anchors[1:])}


def render(data, as_of=None, include_unpublished=False):
    """Render the page text from parsed JSON data. Raises GenError."""
    if not isinstance(data, dict):
        raise GenError("top level must be an object")
    if data.get("schemaVersion") != SCHEMA_VERSION:
        raise GenError("schemaVersion must be %d, got %r"
                       % (SCHEMA_VERSION, data.get("schemaVersion")))
    rows = data.get("rows")
    dates = validate_rows(rows)
    sanitize_rows(rows)
    published = [r for r in rows if r["publish"] or include_unpublished]
    published.sort(key=lambda r: (r["provider"].lower(), r["provider"],
                                  ATTACHMENT_TYPES.index(r["attachmentType"]),
                                  r["id"]))
    if as_of is None:
        as_of = max((dates[r["id"]][1] for r in published), default=None)
    if as_of is not None:
        for row in published:
            if dates[row["id"]][1] > as_of:
                raise GenError("%s: lastTested %s is after --as-of %s"
                               % (row["id"], row["lastTested"], as_of))
    anchors = section_anchor_map(published, rows)
    providers_order, real_providers, shared_kinds, titles = section_plan(
        published, rows)
    fixture_providers = providers_order[len(real_providers):]
    fixture_rows_pub = [r for r in published if r["provider"] in fixture_providers]
    fixture_anchors = (section_anchor_map(fixture_rows_pub, rows)
                       if fixture_rows_pub else {})
    for row in published:
        expected = anchors[("section", row["provider"], row["attachmentType"])]
        if row["provider"] in fixture_providers:
            # Fixtures are excluded from the public anchor map: validate them
            # against their own fixture-only page so their plain anchors stay
            # consistent in every include mode.
            expected = fixture_anchors.get(
                ("section", row["provider"], row["attachmentType"]), expected)
        if row["resultsPageAnchor"] != expected:
            raise GenError("%s: resultsPageAnchor %r does not match the "
                           "generated section anchor %r (heading %r)"
                           % (row["id"], row["resultsPageAnchor"], expected,
                              titles[(row["provider"],
                                      row["attachmentType"])]))

    lines = [
        "# %s" % PAGE_TITLE,
        "",
        "Generated by `scripts/provider_results_gen.py` from "
        "`docs/provider-results/provider-results.json`. Do not edit by hand.",
        "",
        "Each row is a recorded result, not a promise: it lists the "
        "content-detected attachment family, its size in bytes, the dates "
        "tested, attempts and arrivals, and the provider's exact status "
        "words. No phone numbers, account names, or secrets are published; "
        "the carrier is named only generically.",
        "",
    ]
    if not published:
        lines += ["No provider results have been recorded yet.", ""]
    for provider in providers_order:
        lines += ["## %s" % _inline(provider), ""]
        for kind in ATTACHMENT_TYPES:
            section_rows = [r for r in published
                            if r["provider"] == provider
                            and r["attachmentType"] == kind]
            if not section_rows:
                continue
            lines += ["### %s" % titles[(provider, kind)], ""]
            for row in section_rows:
                lines += _render_row(row, dates[row["id"]], as_of)
    text = "\n".join(lines)
    if not text.endswith("\n"):
        text += "\n"
    # Final fail-closed scan of the rendered page. Marked message ids are
    # the only allowed digit-run-shaped strings, so exempt their exact id
    # VALUEs as word-boundary spans only; the formatted-phone rule runs here
    # too (the clean baseline page has 0 matches; sizes keep their commas and
    # dates their dashes, which break the phone separators).
    marked = [value for row in published for value in _marked_message_ids(row)]
    _scan_text(text, "rendered page", allow=tuple(marked), spoof=False,
               brands=False)
    for row in published:
        if row["evidencePath"] and row["evidencePath"] in text:
            raise GenError("sanitization: evidencePath rendered for %s" % row["id"])
    return text


def _render_row(row, row_dates, as_of):
    first, last = row_dates
    stale = as_of is not None and (as_of - last).days > STALE_DAYS
    if stale:
        tested_line = ("last tested %s, results older than 90 days shown "
                       "as not recently tested" % row["lastTested"])
    else:
        tested_line = "last tested %s" % row["lastTested"]
    if row["size"] is not None:
        size_line = ("  - Attachment: %s (content-detected), %s bytes"
                     % (row["attachmentType"], format(row["size"], ",")))
    elif row.get("sizeMinBytes") in (None, 0) and row.get("sizeMaxBytes") is None:
        size_line = "  - Attachment: %s (content-detected)" % row["attachmentType"]
    else:
        size_line = ("  - Attachment: %s (content-detected), size window %s-%s bytes"
                     % (row["attachmentType"],
                        format(row.get("sizeMinBytes") or 0, ","),
                        format(row.get("sizeMaxBytes") or 0, ",")))
    lines = [
        "- **id:** `%s`" % row["id"],
        "  - Route: %s" % _inline(row["route"]),
        "  - Tier: %s" % compute_tier(row),
        size_line,
        "  - Attempts: %d; arrived: %d" % (row["attempts"], row["arrived"]),
        "  - First tested: %s" % row["firstDate"],
        "  - %s" % tested_line,
    ]
    if row["carrier"]:
        lines.append("  - Carrier: %s" % GENERIC_CARRIER)
    for status in row["statusesSeen"]:
        lines.append("  - Provider status (exact): %s" % _code_span(status))
    for words in row["exactWords"]:
        lines.append("  - Provider words (exact): %s" % _code_span(words))
    for value in _marked_message_ids(row):
        lines.append("  - Provider message id: %s" % _code_span(value))
    if row["triggerWhen"]:
        lines.append("  - When this applies: %s" % _inline(row["triggerWhen"]))
    if row["fallbackNote"]:
        lines.append("  - Fallback: %s" % _inline(row["fallbackNote"]))
    if row["plainText"]:
        lines.append("  - Plain text: %s" % _inline(row["plainText"]))
    wording_status = row.get("plainTextStatus")
    if wording_status and row["plainText"] and "interim" in wording_status.lower():
        # INTERIM wording must never be published unmarked: flag line rides
        # the row so draft wording carries its approval status.
        lines.append("  - Wording: %s" % _inline(wording_status))
    if row["supportMessageTemplate"]:
        lines.append("  - Support message template: %s"
                     % _code_span(row["supportMessageTemplate"]))
    lines.append("")
    return lines


def load_data(path):
    try:
        return json.loads(Path(path).read_text(encoding="utf-8"))
    except OSError as exc:
        raise GenError("cannot read %s: %s" % (path, exc)) from exc
    except json.JSONDecodeError as exc:
        raise GenError("%s: invalid JSON: %s" % (path, exc)) from exc


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--root", default=".")
    ap.add_argument("--input", default=None,
                    help="default: <root>/%s" % DEFAULT_INPUT)
    ap.add_argument("--output", default=None,
                    help="default: <root>/%s" % DEFAULT_OUTPUT)
    ap.add_argument("--as-of", default=None,
                    help="reference date YYYY-MM-DD for the 90-day stale "
                         "wording (default: latest lastTested in the data)")
    ap.add_argument("--include-unpublished", action="store_true",
                    help="also render publish=false rows (tests/fixtures only)")
    ap.add_argument("--check", action="store_true",
                    help="verify the output file matches the generated page; write nothing")
    args = ap.parse_args(argv)
    root = Path(args.root)
    input_path = Path(args.input) if args.input else root / DEFAULT_INPUT
    output_path = Path(args.output) if args.output else root / DEFAULT_OUTPUT
    try:
        as_of = None
        if args.as_of:
            try:
                as_of = dt.date.fromisoformat(args.as_of)
            except ValueError:
                print("error: --as-of must be YYYY-MM-DD, got %r" % args.as_of,
                      file=sys.stderr)
                return 2
            if not DATE_RE.match(args.as_of):
                print("error: --as-of must be YYYY-MM-DD, got %r" % args.as_of,
                      file=sys.stderr)
                return 2
        data = load_data(input_path)
        text = render(data, as_of=as_of,
                      include_unpublished=args.include_unpublished)
    except GenError as exc:
        print("error: %s" % exc, file=sys.stderr)
        return 1
    if args.check:
        try:
            current = output_path.read_text(encoding="utf-8")
        except OSError:
            print("error: --check: %s missing or unreadable" % output_path,
                  file=sys.stderr)
            return 1
        if current != text:
            print("error: --check: %s differs from generated page; rerun "
                  "without --check to regenerate" % output_path, file=sys.stderr)
            return 1
        print("ok: %s matches generated page" % output_path)
        return 0
    try:
        output_path.parent.mkdir(parents=True, exist_ok=True)
        output_path.write_text(text, encoding="utf-8")
    except OSError as exc:
        print("error: cannot write %s: %s" % (output_path, exc), file=sys.stderr)
        return 2
    print("wrote %s" % output_path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
