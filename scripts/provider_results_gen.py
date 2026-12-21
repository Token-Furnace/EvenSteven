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
is --as-of when given, otherwise the latest lastTested in the published rows.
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
import json
import re
import sys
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
    "id", "provider", "route", "attachmentType", "size", "tier",
    "attempts", "arrived", "firstDate", "lastTested", "statusesSeen",
    "messageIds", "carrier", "evidencePath", "resultsPageAnchor",
    "triggerWhen", "fallbackNote", "supportMessageTemplate",
    "plainText", "exactWords", "publish",
)
# plainTextStatus is OPTIONAL (absent rows are final wording): when present it
# qualifies the row's plainText wording, and an INTERIM status renders the
# flag line so draft wording is never published unmarked.
OPTIONAL_FIELDS = ("plainTextStatus",)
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
# Formatted phone-shaped runs: 10-11 digits spread over separators.
FORMATTED_PHONE_RE = re.compile(r"(?<![\dA-Za-z])\+?\d(?:[ .()\-]*\d){9,10}(?![\dA-Za-z])")
IPV4_RE = re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b")
LAB_HOST_RE = re.compile(
    r"(?i)(?:\blocalhost\b|\b[a-z0-9-]+\.(?:local|lan|internal|home|lab|intranet)\b"
    r"|\b[a-z0-9-]*(?:lab|internal|intranet)[a-z0-9-]*\.[a-z]{2,}\b)")
# Single-label internal host: one word carrying a lab/internal marker
# (labbox, internalgw). Common words that merely contain the marker
# (label, collaborate, ...) are excluded so ordinary copy stays clean.
LABWORD_RE = re.compile(
    r"(?i)(?<![A-Za-z0-9-])[a-z0-9-]*(?:lab|internal|intranet|sbc|pbx|gw)"
    r"[a-z0-9-]*(?![A-Za-z0-9-])")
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
    "lab", "internal", "intranet", "sbc", "pbx", "gw",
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
    r"|\bBearer\s+[A-Za-z0-9._~+/=-]{8,}"
    r"|\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\b"
    r"|\b[A-Za-z0-9+/=]{40,}\b)")
URL_RE = re.compile(r"://")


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
    """Anchors for headings in document order, GitHub duplicate-suffixed."""
    seen = {}
    anchors = []
    for heading in headings:
        base = github_slug(heading)
        count = seen.get(base, 0)
        seen[base] = count + 1
        anchors.append(base if count == 0 else "%s-%d" % (base, count))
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
        if row["tier"] not in TIERS:
            raise GenError("%s: tier must be one of %s, got %r"
                           % (row_id, TIERS, row["tier"]))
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


def _scan_text(text, where, allow=(), formatted_phone=True):
    """Fail-closed leak scan over one publishable string."""
    cleaned = text
    for allowed in allow:
        if allowed:
            cleaned = cleaned.replace(allowed, " ")
    checks = [("10+ digit run", DIGITS_RE)]
    if formatted_phone:
        checks.append(("formatted phone-shaped run", FORMATTED_PHONE_RE))
    checks += [("IPv4 address", IPV4_RE),
               ("lab/internal host", LAB_HOST_RE),
               ("single-label lab/internal host", LABWORD_RE),
               ("e-mail address", EMAIL_RE),
               ("labelled account id", ACCOUNT_ID_RE),
               ("URL", URL_RE),
               ("token/secret pattern", TOKEN_RE)]
    for label, pattern in checks:
        for match in pattern.finditer(cleaned):
            token = match.group(0).strip().lower()
            if label == "single-label lab/internal host" and token in LABWORD_STOPWORDS:
                continue
            raise GenError("sanitization: %s in %s: %r"
                           % (label, where, match.group(0)))


def sanitize_rows(rows):
    """Scan every publishable field of every row, plus evidencePath
    format (never rendered, but it lives in the public JSON too).
    Marked message ids are allowed only inside their own rendering."""
    for row in rows:
        row_id = row["id"]
        marked = [e["value"] for e in row["messageIds"] if e["mayPublish"]]
        for field in STRING_FIELDS + LIST_FIELDS:
            value = row[field]
            texts = value if isinstance(value, list) else [value]
            for text in texts:
                _scan_text(text, "%s.%s" % (row_id, field))
        for field in ("triggerWhen", "fallbackNote",
                      "supportMessageTemplate", "plainText"):
            if row[field]:
                _scan_text(row[field], "%s.%s" % (row_id, field))
        for field in OPTIONAL_FIELDS:
            value = row.get(field)
            if value:
                _scan_text(value, "%s.%s" % (row_id, field))
        # carrier is substituted with the generic phrase, but a carrier
        # string carrying a leak pattern still fails closed here via the
        # generic scans below (a plain carrier *name* is substituted).
        if row["carrier"]:
            _scan_text(row["carrier"], "%s.carrier" % row_id)
        for entry in row["messageIds"]:
            if not entry["mayPublish"]:
                _scan_text(entry["value"], "%s.messageIds(unmarked)" % row_id)
            else:
                _scan_text(entry["value"], "%s.messageIds(marked)" % row_id,
                           allow=(entry["value"],))
        evidence = row["evidencePath"]
        if evidence:
            # The lab-not-published/ prefix is the sanctioned marker for
            # unpublished evidence; scan the remainder of the path.
            stripped = re.sub(r"^lab-not-published/", "", evidence)
            for label, pattern in (("10+ digit run", DIGITS_RE),
                                   ("IPv4 address", IPV4_RE),
                                   ("lab/internal host", LAB_HOST_RE),
                                   ("single-label lab/internal host", LABWORD_RE),
                                   ("e-mail address", EMAIL_RE),
                                   ("labelled account id", ACCOUNT_ID_RE),
                                   ("URL", URL_RE)):
                for match in pattern.finditer(stripped):
                    token = match.group(0).strip().lower()
                    if label == "single-label lab/internal host" and token in LABWORD_STOPWORDS:
                        continue
                    raise GenError("sanitization: %s in %s.evidencePath"
                                   % (label, row_id))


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
    # the only allowed digit-run-shaped strings, so remove them first.
    marked = [value for row in published for value in _marked_message_ids(row)]
    # Formatted-phone scanning already ran per publishable field above;
    # the rendered page legitimately contains comma-grouped sizes and
    # dates, so the final pass checks the remaining patterns only.
    _scan_text(text, "rendered page", allow=tuple(marked), formatted_phone=False)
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
        "  - Tier: %s" % row["tier"],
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
