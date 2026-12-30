#!/usr/bin/env python3
"""Locale parity / hardcoded-string / RTL checker (stdlib only, read-only).

Usage:
  python3 scripts/check_locale_parity.py [--root .]
      [--allowlist scripts/locale_allowlist.txt] [--strict] [--json]
      [--resolve-conflicts]   (keep-both union resolver for conflicted trees)

Exit codes: 0 = clean or warnings only, 1 = policy violations,
2 = usage/IO error (missing root/res, unparsable XML, unreadable input).

Text output is one line per finding ``path:line: rule: message`` plus a
summary line. ``--json`` emits the same findings structured, with summary
counts and per-module parity stats.

Rules:
  parity-duplicate   FAIL  duplicate <string> key within one qualifier dir
  parity-missing     FAIL  locale dir missing keys present in base values/
  parity-extra       WARN  locale key not in base (FAIL with --strict)
  parity-plural-quantity FAIL  CLDR semantics (issue #9): every locale's
                            <plurals> entry must contain 'other'. English
                            quantities are NOT forced onto other locales
                            (ja/zh have no 'one'; ar/ru legitimately add
                            few/many/...), and locale-only quantities are
                            allowed, not parity-extra.
  parity-cross-module-locale FAIL  shell-ui ships a values-* locale that
                            app's res/xml/locales_config.xml does not
                            advertise (shell-ui locales must be a subset
                            of the advertised app locales).
  parity-format-args FAIL  <string>/<plurals item> present in both base and
                            locale whose format-argument multiset
                            (index + conversion) differs (issue #9). Positional
                            reordering (%2$s %1$s) is accepted; %% escapes
                            are not arguments. A locale-only plurals quantity
                            is compared against the locale's own 'other' item
                            (falling back to the base 'other').
  parity-empty       FAIL  empty/whitespace-only <string> value
  parity-stale-locale WARN locale dir not listed in res/xml/locales_config.xml
                           (when present; iw<->he and zh-rCN<->zh-CN mapped)
  hardcoded-pure     FAIL  Text("...") / contentDescription = "..." /
                           Toast.makeText(..., "...") with a pure literal
                           (no unescaped $), unless allowlisted. The Text
                           pattern is the substring ``Text("`` as in the
                           issue-9 audit, so it also catches *Text helpers
                           (e.g. setContentText / newPlainText), including a
                           positional string literal on the line after
                           ``Text(`` and named ``text = "..."`` arguments
                           (same-line or on their own continuation line).
                           Matches in // comments and on Log./println lines
                           are skipped.
  hardcoded-interpolated WARN same patterns with an interpolated literal ($);
                           also interpolated ``"Label: $value"`` joins in
                           ui/dialpad + ui/components files and the display
                           separator joinToString(" • ") anywhere (hardcoded
                           word order/separator cannot localize or mirror).
                           Interpolated findings stay warnings, never FAIL.
  rtl-attr           FAIL  paddingLeft/Right, marginLeft/Right,
                           layout_marginLeft/Right, drawableLeft/Right,
                           layout_alignParentLeft/Right, layout_toLeftOf/
                           RightOf, gravity containing left|right,
                           translateX, offset(x = ...)
  rtl-ltr-pin        WARN  textDirection = TextDirection.Ltr or
                           LocalLayoutDirection provides LayoutDirection.Ltr,
                           unless allowlisted
  manifest-locale-config WARN module ships values-* dirs and/or declares
                           supportsRtl="true" but its AndroidManifest lacks
                           android:localeConfig
  allowlist-stale    WARN  allowlist entry that matched no finding

Allowlist format (one entry per line): ``path:literal-or-substring # reason``
Paths are root-relative (a trailing-path suffix match is also accepted);
the literal is matched as a substring of the flagged line/literal.
"""

import argparse
import json
from bisect import bisect_right
import os
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


class CheckerIOError(Exception):
    """Usage/IO problem -> exit 2."""


PRUNE_DIRS = {".git", ".gradle", "__pycache__", "build"}

TEXT_RE = re.compile(r'Text\s*\(\s*"((?:\\.|[^"\\])*)"')
# Named-argument forms the positional pattern misses, e.g.
#   Text(text = "...")          (same line)
#   Text(                       (continuation line starting with text =)
#       text = "...",
TEXT_INLINE_NAMED_RE = re.compile(r'\bText\(\s*text\s*=\s*"((?:\\.|[^"\\])*)"')
TEXT_ARG_NAMED_RE = re.compile(r'^\s*text\s*=\s*"((?:\\.|[^"\\])*)"')
# Display bullet separator: joinToString(" • ") hardcodes both the separator
# and the left-to-right join order of already-localized parts (issue #9).
BULLET_JOIN_RE = re.compile(r'joinToString\(\s*" • "')
STRING_LITERAL_RE = re.compile(r'"((?:\\.|[^"\\])*)"')
# Files where an interpolated "Label: $value" literal is user-visible copy
# whose word order must come from a string resource, not code.
COLON_JOIN_SCOPES = ("/ui/dialpad/", "/ui/components/")
CONTENT_DESC_RE = re.compile(r'contentDescription\s*=\s*"((?:\\.|[^"\\])*)"')
TOAST_RE = re.compile(r"Toast\.makeText\s*\(")
LOG_RE = re.compile(r"\bLog\s*\.|\bprintln\s*\(")
STRING_NAME_RE = re.compile(r"""<string\b[^>]*\bname\s*=\s*(?:"([^"]+)"|'([^']+)')""")
PLURALS_NAME_RE = re.compile(r"""<plurals\b[^>]*\bname\s*=\s*(?:"([^"]+)"|'([^']+)')""")
PLURALS_ITEM_RE = re.compile(
    r"""<item\b[^>]*\bquantity\s*=\s*(?:"([^"]+)"|'([^']+)')"""
)

RTL_TOKEN_RE = re.compile(
    r"\b(?:layout_marginLeft|layout_marginRight|layout_alignParentLeft"
    r"|layout_alignParentRight|layout_toLeftOf|layout_toRightOf"
    r"|paddingLeft|paddingRight|marginLeft|marginRight"
    r"|drawableLeft|drawableRight|translateX)\b"
)
GRAVITY_RE = re.compile(r"\bgravity\b.*?\b(left|right)\b", re.IGNORECASE)
# Matches XML gravity="left|..." and Kotlin gravity = Gravity.LEFT.
OFFSET_X_RE = re.compile(r"\boffset\s*\(\s*x\s*=")
LTR_TEXT_RE = re.compile(r"textDirection\s*=\s*TextDirection\.Ltr\b")
LTR_LAYOUT_RE = re.compile(
    r"LocalLayoutDirection\s+provides\s+LayoutDirection\.Ltr\b"
)


def rel_posix(root, path):
    """Root-relative posix path for output/findings."""
    p = Path(path)
    try:
        return p.relative_to(root).as_posix()
    except ValueError:
        pass
    try:
        return p.resolve().relative_to(Path(root).resolve()).as_posix()
    except Exception:
        return p.as_posix()


def add(findings, path, line, rule, severity, message):
    findings.append(
        {
            "path": path,
            "line": int(line),
            "rule": rule,
            "severity": severity,
            "message": message,
        }
    )


# ---------------------------------------------------------------- allowlist

# These texts ship English only in v1.2.0 (Shri's decision, #958, #1654, #1644). Keep this list minimal.
ENGLISH_ONLY_KEYS = {
    # #958: caller lookup label on the ringing screen
    "spam_chip_headline",
    "spam_chip_attribution",
    "spam_chip_reports",
    # #958: the setting that turns the lookup on
    "screening_lookup_title",
    "screening_lookup_subtitle",
    "screening_lookup_consent_title",
    "screening_lookup_consent_when",
    "screening_lookup_consent_ip",
    "screening_lookup_consent_time",
    "screening_lookup_consent_app",
    "screening_lookup_consent_retention",
    "screening_lookup_consent_lines",
    "screening_lookup_consent_warns",
    "screening_lookup_turn_on",
    "screening_lookup_action_off",
    "screening_lookup_action_warn",
    # #1654: network notice (Shri's decision)
    "channel_network_change",
    "notif_network_change_title",
    "notif_network_change_text",
    "role_held_both_title",
    "role_held_both_body",
    "role_held_calls_title",
    "role_held_calls_body",
    "role_held_texts_title",
    "role_held_texts_body",
    # #1507: approved English copy only.
    "setup_texts_title",
    "setup_texts_body",
    "setup_texts_instructions",
}


class AllowlistEntry:
    def __init__(self, path, literal, reason, raw, line):
        self.path = path
        self.literal = literal
        self.reason = reason
        self.raw = raw
        self.line = line
        self.used = False


def parse_allowlist(root, allowlist_arg):
    """Return (entries, allowlist_rel_path_or_None)."""
    explicit = allowlist_arg is not None
    if explicit:
        p = Path(allowlist_arg)
        if not p.is_absolute():
            p = Path(root) / p
    else:
        p = Path(root) / "scripts" / "locale_allowlist.txt"
    if not p.is_file():
        if explicit:
            raise CheckerIOError(f"allowlist not found: {p}")
        return [], None
    allow_rel = rel_posix(root, p)
    try:
        lines = p.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError as e:
        raise CheckerIOError(f"unreadable allowlist {allow_rel}: {e}") from e
    entries = []
    for n, rawline in enumerate(lines, 1):
        raw = rawline.strip()
        if not raw or raw.startswith("#"):
            continue
        reason = ""
        entry_part = raw
        idx = raw.find(" #")
        if idx != -1:
            entry_part = raw[:idx].rstrip()
            reason = raw[idx + 2 :].strip()
        if ":" not in entry_part:
            entries.append(AllowlistEntry("", entry_part, reason, raw, n))
            continue
        path_part, literal = entry_part.split(":", 1)
        entries.append(
            AllowlistEntry(
                path_part.strip(), literal.strip(), reason, raw, n
            )
        )
    return entries, allow_rel


def allowlist_matches(entries, rel_path, line_text, literal_text=None):
    for e in entries:
        if not e.path or not e.literal:
            continue
        ep = e.path.replace("\\", "/")
        while ep.startswith("./"):
            ep = ep[2:]
        if not (rel_path == ep or rel_path.endswith("/" + ep)):
            continue
        if e.literal in line_text or (
            literal_text is not None and e.literal in literal_text
        ):
            e.used = True
            return True
    return False


# ---------------------------------------------------------------- discovery

def discover(root):
    res_dirs, manifests, kt_files, xml_files = [], [], [], []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = sorted(d for d in dirnames if d not in PRUNE_DIRS)
        d = Path(dirpath)
        if (
            d.name == "res"
            and d.parent.name in ("main", "visualVoicemailOn")
            and d.parent.parent.name == "src"
        ):
            res_dirs.append(d)
        for fn in sorted(filenames):
            f = d / fn
            parts = f.parts
            # under .../src/main/... ?
            in_main = any(
                parts[i] == "src" and i + 1 < len(parts) and parts[i + 1] in ("main", "visualVoicemailOn")
                for i in range(len(parts) - 1)
            )
            if not in_main:
                continue
            rel_parts = rel_posix(root, f).split("/")
            if "test" in rel_parts or "androidTest" in rel_parts:
                continue
            if fn == "AndroidManifest.xml":
                manifests.append(f)
            if fn.endswith(".kt"):
                kt_files.append(f)
            elif fn.endswith(".xml"):
                xml_files.append(f)
    res_dirs.sort()
    manifests.sort()
    kt_files.sort()
    xml_files.sort()
    return res_dirs, manifests, kt_files, xml_files


# ------------------------------------------------------------------ helpers

def parse_xml(path, rel):
    try:
        return ET.parse(path).getroot()
    except ET.ParseError as e:
        raise CheckerIOError(f"unparsable XML: {rel}: {e}") from e
    except OSError as e:
        raise CheckerIOError(f"unreadable XML: {rel}: {e}") from e


def read_lines(path, rel):
    try:
        return path.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError as e:
        raise CheckerIOError(f"unreadable file: {rel}: {e}") from e


# values-v33 and the like select by API level, not by language.
API_LEVEL_DIR_RE = re.compile(r"values-v\d+$")


def is_locale_dir(path):
    return (path.is_dir() and path.name.startswith("values-")
            and not API_LEVEL_DIR_RE.match(path.name))


def canonical_locale(token, from_dir=False):
    t = token.strip()
    if t.startswith("b+"):
        t = "-".join(t[2:].split("+"))
    elif from_dir and "-r" in t:
        lang, region = t.split("-r", 1)
        t = f"{lang}-{region}"
    parts = t.split("-")
    if parts and parts[0].lower() == "iw":
        parts[0] = "he"
    return "-".join(parts).lower()


def strip_line_comment(line):
    """Kotlin code before a // comment (// inside a "..." string kept)."""
    in_str = False
    esc = False
    i = 0
    while i < len(line):
        c = line[i]
        if in_str:
            if esc:
                esc = False
            elif c == "\\":
                esc = True
            elif c == '"':
                in_str = False
        elif c == '"':
            in_str = True
        elif c == "/" and i + 1 < len(line) and line[i + 1] == "/":
            return line[:i]
        i += 1
    return line


def strip_xml_comment(line):
    idx = line.find("<!--")
    return line if idx == -1 else line[:idx]


def split_call_args(text, start):
    """Split top-level args of a call whose '(' is just before `start`.

    Returns list of raw arg strings, or [] if the call does not close on
    this line (multi-line call: line-based scan skips it)."""
    args = []
    depth_paren = depth_brack = depth_brace = 0
    in_str = False
    esc = False
    cur = []
    i = start
    while i < len(text):
        c = text[i]
        if in_str:
            cur.append(c)
            if esc:
                esc = False
            elif c == "\\":
                esc = True
            elif c == '"':
                in_str = False
        elif c == '"':
            in_str = True
            cur.append(c)
        elif c == "(":
            depth_paren += 1
            cur.append(c)
        elif c == ")":
            if depth_paren == 0 and depth_brack == 0 and depth_brace == 0:
                args.append("".join(cur))
                return args
            depth_paren -= 1
            cur.append(c)
        elif c == "[":
            depth_brack += 1
            cur.append(c)
        elif c == "]":
            depth_brack -= 1
            cur.append(c)
        elif c == "{":
            depth_brace += 1
            cur.append(c)
        elif c == "}":
            depth_brace -= 1
            cur.append(c)
        elif c == "," and depth_paren == 0 and depth_brack == 0 and depth_brace == 0:
            args.append("".join(cur))
            cur = []
        else:
            cur.append(c)
        i += 1
    return []


def is_interpolated(literal):
    return bool(re.search(r"(?<!\\)\$", literal))


def short_literal(literal, limit=120):
    r = repr(literal)
    return r if len(r) <= limit else r[: limit - 3] + "..."


# ---------------------------------------------------------------- format args

FORMAT_SPEC_RE = re.compile(
    r"%"
    r"(?:(\d+)\$)?"          # optional positional index
    # Flags: deliberately no space flag. A literal percent followed
    # by a word ("50% off", "100% done") must stay literal text; with
    # ' ' in this class the word space is consumed as the space flag
    # and the next letter becomes a phantom conversion (% o, % d).
    r"([#0\-+]*)"
    r"(\d+|\*)?"             # width (numeric or '*')
    r"(?:\.(\d+|\*))?"       # precision
    r"(?:hh|ll|h|l)?"        # length modifiers
    r"([diouxXeEfFgGcrsa%])" # conversion
)


def format_args(literal):
    """Return the ordered list of format arguments as ``(index, conv)``.

    Positional ``%1$s`` uses index ``1``; sequential ``%s`` gets successive
    indices 1,2,3.... A ``%%`` escape is not an argument. Sequential specs
    continue after the highest index seen so mixing styles compares sanely.
    """
    args = []
    next_seq = 0
    i = 0
    n = len(literal)
    while i < n:
        if literal[i] != "%":
            i += 1
            continue
        m = FORMAT_SPEC_RE.match(literal, i)
        if not m:
            # Lone '%' not followed by a valid specifier: treat literally.
            i += 1
            continue
        idx, _flags, _width, _prec, conv = m.groups()
        if conv == "%":
            # Escaped percent, not an argument.
            i = m.end()
            continue
        if idx is not None:
            arg_index = int(idx)
            next_seq = max(next_seq, arg_index)
        else:
            next_seq += 1
            arg_index = next_seq
        args.append((arg_index, conv))
        i = m.end()
    return args


def read_lines(path, rel):
    try:
        return path.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError as e:
        raise CheckerIOError(f"unreadable file: {rel}: {e}") from e


def parse_plurals_xml(xml_root, rel_xf, lines):
    """Extract plurals items from an XML root, with line numbers.

    Walks the tree in document order (matching ``iter("plurals")`` /
    ``iter("item")``) and pairs each <item quantity=...> with the line of its
    matching opening tag found by scanning raw lines.
    """
    plurals_q = {}
    item_q = {}
    for ln, text in enumerate(lines, 1):
        for m in PLURALS_NAME_RE.finditer(text):
            n = m.group(1) or m.group(2)
            plurals_q.setdefault(n, []).append(ln)
        for m in PLURALS_ITEM_RE.finditer(text):
            q = m.group(1) or m.group(2)
            item_q.setdefault(q, []).append(ln)

    out = []
    seen_p = {}
    seen_i = {}
    for plurals_el in xml_root.iter("plurals"):
        pname = plurals_el.get("name")
        if pname is None:
            continue
        taken_p = f"{rel_xf}\0{id(plurals_el)}\0name"
        pi = seen_p.get(taken_p, 0)
        seen_p[taken_p] = pi + 1
        for item in plurals_el.findall("item"):
            q = item.get("quantity")
            if q is None:
                continue
            taken_i = f"{rel_xf}\0{pname}\0{q}"
            ii = seen_i.get(taken_i, 0)
            i_line = item_q[q][ii] if ii < len(item_q.get(q, [])) else 1
            seen_i[taken_i] = ii + 1
            out.append(
                {
                    "name": pname,
                    "quantity": q,
                    "path": rel_xf,
                    "line": i_line,
                    "value": "".join(item.itertext()),
                }
            )
    return out


# ------------------------------------------------------------------- parity

def check_parity(root, res_dirs, strict, findings, stats):
    for res_dir in res_dirs:
        rel_res = rel_posix(root, res_dir)
        module = rel_posix(root, res_dir.parent.parent.parent)
        qualifiers = {}  # name -> {"entries": [...], "plurals": [...], "uniq": set}
        base_keys = set()
        base_plurals = []

        value_dirs = sorted(
            (d for d in res_dir.iterdir() if d.is_dir() and d.name.startswith("values")),
            key=lambda d: d.name,
        ) if res_dir.is_dir() else []

        for vdir in value_dirs:
            entries = []
            plurals_entries = []
            for xf in sorted(vdir.glob("*.xml")):
                rel_xf = rel_posix(root, xf)
                xml_root = parse_xml(xf, rel_xf)
                lines = read_lines(xf, rel_xf)
                # line numbers per key occurrence, in document order
                line_queues = {}
                for ln, text in enumerate(lines, 1):
                    for m in STRING_NAME_RE.finditer(text):
                        key = m.group(1) or m.group(2)
                        line_queues.setdefault(key, []).append(ln)
                seen_in_file_pos = {}
                for el in xml_root.iter("string"):
                    name = el.get("name")
                    if name is None:
                        continue
                    q = line_queues.get(name, [])
                    # per-file occurrence index for this key/file queue
                    taken_key = f"{rel_xf}\0{name}"
                    idx = seen_in_file_pos.get(taken_key, 0)
                    line_no = q[idx] if idx < len(q) else 1
                    seen_in_file_pos[taken_key] = idx + 1
                    value = "".join(el.itertext())
                    entries.append(
                        {"key": name, "path": rel_xf, "line": line_no, "value": value}
                    )
                # plurals items (plurals name + item quantity)
                plurals_entries.extend(parse_plurals_xml(xml_root, rel_xf, lines))
            # duplicate / empty (per qualifier dir)
            first_seen = {}
            for e in entries:
                if e["key"] in first_seen:
                    fp, fl = first_seen[e["key"]]
                    add(
                        findings, e["path"], e["line"], "parity-duplicate", "fail",
                        f"duplicate string key '{e['key']}' in {vdir.name} "
                        f"(first defined at {fp}:{fl})",
                    )
                else:
                    first_seen[e["key"]] = (e["path"], e["line"])
                if not e["value"].strip():
                    add(
                        findings, e["path"], e["line"], "parity-empty", "fail",
                        f"empty string value for key '{e['key']}' in {vdir.name}",
                    )
            qualifiers[vdir.name] = {
                "entries": entries,
                "plurals": plurals_entries,
                "uniq": {e["key"] for e in entries},
                "first_string": {},
                "first_plural": {},
            }
            for e in entries:
                qualifiers[vdir.name]["first_string"].setdefault(e["key"], e)
            for e in plurals_entries:
                qualifiers[vdir.name]["first_plural"].setdefault(
                    (e["name"], e["quantity"]), e
                )
            if vdir.name == "values":
                base_keys = {e["key"] for e in entries}
                base_plurals = plurals_entries

        locale_names = [n for n in qualifiers
                        if n != "values" and not API_LEVEL_DIR_RE.match(n)]
        severity_extra = "fail" if strict else "warn"
        for qual in sorted(locale_names):
            info = qualifiers[qual]
            keys = info["uniq"]
            # path anchor for missing keys: first xml in locale dir, else dir
            vdir = res_dir / qual
            xmls = sorted(vdir.glob("*.xml")) if vdir.is_dir() else []
            anchor = rel_posix(root, xmls[0]) if xmls else rel_posix(root, vdir)
            for key in sorted(base_keys - keys - ENGLISH_ONLY_KEYS):
                add(
                    findings, anchor, 1, "parity-missing", "fail",
                    f"missing string key '{key}' present in base values "
                    f"(locale {qual})",
                )
            first_entry = {}
            for e in info["entries"]:
                first_entry.setdefault(e["key"], e)
            for key in sorted(keys - base_keys):
                e = first_entry[key]
                add(
                    findings, e["path"], e["line"], "parity-extra",
                    severity_extra,
                    f"extra string key '{key}' not in base values (locale {qual})",
                )

        # ---- plurals quantities parity (issue #9, CLDR semantics) ----
        # Only 'other' is mandatory in every locale. English quantities are
        # NOT forced onto other locales (CLDR: ja/zh have no 'one'; ar/ru/uk
        # legitimately carry few/many/... that English lacks), and
        # locale-only quantities are allowed rather than parity-extra.
        # Format-arg parity for a locale-only quantity is checked below
        # against the locale's own 'other' item.
        base_plurals_by_name = {}
        for e in base_plurals:
            base_plurals_by_name.setdefault(e["name"], {})[e["quantity"]] = e
        # The base entry is a subject, not only an anchor: every base
        # <plurals> must itself contain the mandatory 'other' item.
        for pname in sorted(base_plurals_by_name):
            bq = base_plurals_by_name[pname]
            if "other" not in bq:
                anchor = bq[sorted(bq)[0]]
                add(
                    findings, anchor["path"], anchor["line"],
                    "parity-plural-quantity", "fail",
                    f"plurals '{pname}' quantity 'other' missing in base "
                    f"values (CLDR: 'other' is mandatory in every locale, "
                    f"including the base)",
                )
        for qual in sorted(locale_names):
            qinfo = qualifiers[qual]
            loc_plurals_by_name = {}
            for e in qinfo["plurals"]:
                loc_plurals_by_name.setdefault(e["name"], {})[e["quantity"]] = e
            for pname in sorted(base_plurals_by_name.keys() - ENGLISH_ONLY_KEYS):
                bq = base_plurals_by_name[pname]
                lq = loc_plurals_by_name.get(pname, {})
                if "other" not in lq:
                    anchor = bq.get("other") or bq[sorted(bq)[0]]
                    add(
                        findings, anchor["path"], anchor["line"],
                        "parity-plural-quantity", "fail",
                        f"plurals '{pname}' quantity 'other' missing in "
                        f"locale {qual} (CLDR: 'other' is mandatory; "
                        f"English quantities are not forced onto locales)",
                    )
            # Orphan locale-only entries (no base plurals of this name)
            # are subjects too: they must contain 'other', which the
            # format-args pass below then uses as their reference.
            for pname in sorted(set(loc_plurals_by_name) - set(base_plurals_by_name)):
                lq = loc_plurals_by_name[pname]
                if "other" not in lq:
                    anchor = lq[sorted(lq)[0]]
                    add(
                        findings, anchor["path"], anchor["line"],
                        "parity-plural-quantity", "fail",
                        f"plurals '{pname}' quantity 'other' missing in "
                        f"locale {qual} (CLDR: 'other' is mandatory; "
                        f"locale-only plurals are checked too)",
                    )

        # ---- format-argument parity (issue #9) ----
        # For every <string> and plurals <item> present in both base and
        # locale, the argument multiset (index + conversion) must match.
        # Positional reordering (%2$s %1$s) is OK (compared by index/type).
        if "values" not in qualifiers:
            if locale_names:
                raise CheckerIOError(
                    f"missing base values/ for module {module}: "
                    f"locale dirs {sorted(locale_names)} have no base "
                    f"to compare against"
                )
            base_first_string = {}
            base_first_plural = {}
        else:
            base_first_string = qualifiers["values"]["first_string"]
            base_first_plural = qualifiers["values"]["first_plural"]

        def _report_fmt(loc_value, base_value, label, e):
            base_args = format_args(base_value)
            loc_args = format_args(loc_value)
            if sorted(base_args) != sorted(loc_args):
                add(
                    findings, e["path"], e["line"], "parity-format-args", "fail",
                    f"format args for '{label}' differ from reference: "
                    f"reference={base_args} locale={loc_args}",
                )

        for qual in sorted(locale_names):
            qinfo = qualifiers[qual]
            for key in sorted(base_first_string):
                e_loc = qinfo["first_string"].get(key)
                if e_loc is not None:
                    _report_fmt(
                        e_loc["value"],
                        base_first_string[key]["value"],
                        f"string '{key}'",
                        e_loc,
                    )
            # Every locale plurals item is checked, including quantities
            # English does not have (CLDR few/many/...): the reference is
            # the base item of the same quantity when present, else the
            # locale's own 'other' item, else the base 'other' item.
            loc_plural_by_name = {}
            for (pname, qty), e_loc in sorted(qinfo["first_plural"].items()):
                loc_plural_by_name.setdefault(pname, {})[qty] = e_loc
            base_plural_names = {name for name, _qty in base_first_plural}
            for pkey, e_loc in sorted(qinfo["first_plural"].items()):
                pname, qty = pkey
                if pname not in base_plural_names:
                    ref = loc_plural_by_name.get(pname, {}).get("other")
                else:
                    ref = base_first_plural.get(pkey)
                    if ref is None:
                        ref = loc_plural_by_name.get(pname, {}).get("other")
                    if ref is None:
                        ref = base_first_plural.get((pname, "other"))
                if ref is not None:
                    _report_fmt(
                        e_loc["value"],
                        ref["value"],
                        f"plurals '{pname}'/{qty}",
                        e_loc,
                    )

        # stale locale dirs vs locales_config.xml (when present)
        lc = res_dir / "xml" / "locales_config.xml"
        if lc.is_file():
            rel_lc = rel_posix(root, lc)
            lc_root = parse_xml(lc, rel_lc)
            configured = set()
            for el in lc_root.iter():
                for k, v in el.attrib.items():
                    if k.rsplit("}", 1)[-1] == "name" and v:
                        configured.add(canonical_locale(v))
            for qual in sorted(locale_names):
                canon = canonical_locale(qual[len("values-"):], from_dir=True)
                if canon not in configured:
                    add(
                        findings, rel_posix(root, res_dir / qual), 1,
                        "parity-stale-locale", "warn",
                        f"locale dir '{qual}' not listed in {rel_lc}",
                    )

        stats["modules"].append(
            {
                "module": module,
                "res": rel_res,
                "base_keys": len(base_keys),
                "locale_dirs": len(locale_names),
                "locales": {
                    q: len(qualifiers[q]["uniq"]) for q in sorted(locale_names)
                },
            }
        )

    # ---- cross-module locales (issue #9) ----
    # shell-ui is consumed by both the shell and the full app; every locale
    # it ships must be advertised by app's locales_config. shell-ui having
    # *fewer* locales than app advertises is fine (subset, not equality).
    by_module = {
        rel_posix(root, rd.parent.parent.parent): rd for rd in res_dirs
    }
    app_res = by_module.get("app")
    shell_ui_res = by_module.get("shell-ui")
    if app_res is not None and shell_ui_res is not None:
        app_lc = app_res / "xml" / "locales_config.xml"
        if app_lc.is_file():
            rel_app_lc = rel_posix(root, app_lc)
            advertised = {
                canonical_locale(v)
                for el in parse_xml(app_lc, rel_app_lc).iter()
                for k, v in el.attrib.items()
                if k.rsplit("}", 1)[-1] == "name" and v
            }
            for vdir in sorted(shell_ui_res.iterdir()):
                if not is_locale_dir(vdir):
                    continue
                canon = canonical_locale(vdir.name[len("values-"):], from_dir=True)
                if canon not in advertised:
                    add(
                        findings, rel_posix(root, vdir), 1,
                        "parity-cross-module-locale", "fail",
                        f"shell-ui locale dir '{vdir.name}' is not advertised "
                        f"in {rel_app_lc} (shell-ui locales must be a subset "
                        f"of app advertised locales)",
                    )


# ------------------------------------------------------------ source scans

def check_hardcoded_and_rtl(root, kt_files, xml_files, entries, findings):
    # Kotlin: hardcoded literals + RTL attrs + LTR pins
    for kf in kt_files:
        rel = rel_posix(root, kf)
        rows = [(ln, strip_line_comment(raw))
                for ln, raw in enumerate(read_lines(kf, rel), 1)]
        # (line, literal) already reported (or allowlisted) for this file, so
        # the multiline pass below does not double-report the per-line hits.
        reported = set()

        def log_before(pos, line_text):
            m = LOG_RE.search(line_text[:pos])
            return bool(m)

        def handle_literal(literal, kind, line_no, line_text, force_warn=False):
            if (line_no, literal) in reported:
                return
            reported.add((line_no, literal))
            if allowlist_matches(entries, rel, line_text, literal):
                return
            if force_warn or is_interpolated(literal):
                if kind.startswith("joinToString"):
                    message = (
                        f"hardcoded display join {short_literal(literal)} in "
                        f"{kind}; join localized parts via a string resource "
                        f"so separator and order can localize/mirror"
                    )
                else:
                    message = (
                        f"interpolated hardcoded string {short_literal(literal)} "
                        f"in {kind}; use a string resource with format args"
                    )
                add(findings, rel, line_no, "hardcoded-interpolated", "warn", message)
            else:
                add(
                    findings, rel, line_no, "hardcoded-pure", "fail",
                    f"hardcoded string {short_literal(literal)} in {kind}; "
                    f"move to strings.xml",
                )

        for ln, code in rows:
            if not code.strip():
                continue

            for m in TEXT_RE.finditer(code):
                if not log_before(m.start(), code):
                    handle_literal(m.group(1), 'Text("...")', ln, code)
            for pat in (TEXT_INLINE_NAMED_RE, TEXT_ARG_NAMED_RE):
                for m in pat.finditer(code):
                    if not log_before(m.start(), code):
                        handle_literal(
                            m.group(1), 'Text(text = "...")', ln, code)
            for m in CONTENT_DESC_RE.finditer(code):
                if not log_before(m.start(), code):
                    handle_literal(m.group(1), "contentDescription", ln, code)
            for m in TOAST_RE.finditer(code):
                if log_before(m.start(), code):
                    continue
                args = split_call_args(code, m.end())
                if len(args) >= 2:
                    second = args[1].strip()
                    lm = re.match(r'"((?:\\.|[^"\\])*)"', second)
                    if lm:
                        handle_literal(
                            lm.group(1), "Toast.makeText", ln, code)
            for m in BULLET_JOIN_RE.finditer(code):
                if not log_before(m.start(), code):
                    handle_literal(
                        " • ", 'joinToString(" • ")', ln, code, force_warn=True)
            if any(scope in rel for scope in COLON_JOIN_SCOPES):
                for m in STRING_LITERAL_RE.finditer(code):
                    lit = m.group(1)
                    if is_interpolated(lit) and ": " in lit \
                            and not log_before(m.start(), code):
                        handle_literal(lit, '"Label: $value" join', ln, code)

            for m in RTL_TOKEN_RE.finditer(code):
                add(
                    findings, rel, ln, "rtl-attr", "fail",
                    f"RTL-unsafe attribute '{m.group(0)}'; use Start/End equivalent",
                )
            for m in GRAVITY_RE.finditer(code):
                add(
                    findings, rel, ln, "rtl-attr", "fail",
                    f"RTL-unsafe gravity containing '{m.group(1).lower()}'; "
                    f"use Start/End gravity",
                )
            for m in OFFSET_X_RE.finditer(code):
                add(
                    findings, rel, ln, "rtl-attr", "fail",
                    "RTL-unsafe offset(x = ...); use Start/End-relative offset",
                )
            for pat in (LTR_TEXT_RE, LTR_LAYOUT_RE):
                for m in pat.finditer(code):
                    if allowlist_matches(entries, rel, code, m.group(0)):
                        continue
                    add(
                        findings, rel, ln, "rtl-ltr-pin", "warn",
                        f"explicit LTR pin '{m.group(0)}' "
                        f"(allowlist if intentional)",
                    )

        # Multiline positional Text("..."): the string literal may sit on
        # the line after "Text(" (e.g. DialpadLineSelector's SIP subline),
        # which the per-line pass cannot see. Comments are already stripped
        # per row, so a commented-out Text( spanning lines stays excluded.
        joined = "\n".join(code for _ln, code in rows)
        line_starts = [0]
        for row_code in (c for _ln, c in rows):
            line_starts.append(line_starts[-1] + len(row_code) + 1)
        for m in TEXT_RE.finditer(joined):
            lit = m.group(1)
            idx = bisect_right(line_starts, m.start(1)) - 1
            if idx < 0 or idx >= len(rows):
                continue
            line_no, line_text = rows[idx]
            if (line_no, lit) in reported:
                continue
            col = m.start(1) - line_starts[idx]
            if log_before(col, line_text):
                continue
            handle_literal(lit, 'Text("...")', line_no, line_text)

    # XML: RTL attrs only
    for xf in xml_files:
        rel = rel_posix(root, xf)
        for ln, raw in enumerate(read_lines(xf, rel), 1):
            code = strip_xml_comment(raw)
            if not code.strip():
                continue
            for m in RTL_TOKEN_RE.finditer(code):
                add(
                    findings, rel, ln, "rtl-attr", "fail",
                    f"RTL-unsafe attribute '{m.group(0)}'; use Start/End equivalent",
                )
            for m in GRAVITY_RE.finditer(code):
                add(
                    findings, rel, ln, "rtl-attr", "fail",
                    f"RTL-unsafe gravity containing '{m.group(1).lower()}'; "
                    f"use Start/End gravity",
                )


def check_manifests(root, manifests, findings):
    for mf in manifests:
        rel = rel_posix(root, mf)
        mf_root = parse_xml(mf, rel)
        module = rel_posix(root, mf.parent.parent.parent)
        attr_local = {}
        for el in mf_root.iter():
            for k, v in el.attrib.items():
                attr_local.setdefault(k.rsplit("}", 1)[-1], set()).add(v)
        has_locale_config = bool(attr_local.get("localeConfig"))
        supports_rtl = "true" in attr_local.get("supportsRtl", set())
        res_dir = mf.parent / "res"
        has_values_star = res_dir.is_dir() and any(
            is_locale_dir(d)
            for d in res_dir.iterdir()
        )
        reasons = []
        if has_values_star and not has_locale_config:
            reasons.append(
                "module ships values-* locale dirs but AndroidManifest "
                "lacks android:localeConfig"
            )
        if supports_rtl and not has_locale_config:
            reasons.append(
                "supportsRtl=true but AndroidManifest lacks "
                "android:localeConfig"
            )
        if reasons:
            line_no = 1
            for ln, text in enumerate(read_lines(mf, rel), 1):
                if "<application" in text:
                    line_no = ln
                    break
            add(
                findings, rel, line_no, "manifest-locale-config", "warn",
                f"module '{module}': " + "; ".join(reasons),
            )


# --------------------------------------------------------------------- main

def run(root_arg, allowlist_arg, strict):
    root = Path(root_arg)
    if not root.is_dir():
        raise CheckerIOError(f"root not found or not a directory: {root_arg}")
    entries, allow_rel = parse_allowlist(root, allowlist_arg)
    res_dirs, manifests, kt_files, xml_files = discover(root)
    if not res_dirs:
        raise CheckerIOError(
            f"missing res: no */src/main/res found under {root_arg}"
        )
    findings = []
    stats = {"modules": []}
    check_parity(root, res_dirs, strict, findings, stats)
    check_hardcoded_and_rtl(root, kt_files, xml_files, entries, findings)
    check_manifests(root, manifests, findings)
    for e in entries:
        if not e.used:
            where = allow_rel or "locale_allowlist.txt"
            add(
                findings, where, e.line, "allowlist-stale", "warn",
                f"stale allowlist entry matches no finding: {e.raw!r}",
            )
    findings.sort(key=lambda f: (f["path"], f["line"], f["rule"], f["message"]))
    failures = sum(1 for f in findings if f["severity"] == "fail")
    warnings = sum(1 for f in findings if f["severity"] == "warn")
    by_rule = {}
    for f in findings:
        by_rule[f["rule"]] = by_rule.get(f["rule"], 0) + 1
    summary = {
        "failures": failures,
        "warnings": warnings,
        "total": len(findings),
        "by_rule": dict(sorted(by_rule.items())),
    }
    return findings, summary, stats



_STRING_ENTRY_RE = re.compile(
    r'<string\s[^>]*?name="(?P<name>[^"]+)"[^>]*?(?:/>|>(?P<inner>.*?)</string\s*>)', re.DOTALL)
_CONFLICT_RE = re.compile(
    r"^<<<<<<<[^\n]*\n(?P<ours>.*?)^=======\n(?P<theirs>.*?)^>>>>>>>[^\n]*\n",
    re.DOTALL | re.MULTILINE)


def _string_entries(text):
    """name -> raw element text (first occurrence kept), plus the residue with entries removed."""
    out = {}
    for m in _STRING_ENTRY_RE.finditer(text):
        out.setdefault(m.group("name"), m.group(0))
    residue = _STRING_ENTRY_RE.sub("", text)
    return out, residue


def _entry_inner(raw):
    m = _STRING_ENTRY_RE.match(raw.strip())
    return (m.group("inner") or "").strip() if m else raw.strip()


def resolve_conflicts_in_text(text, rel="<text>"):
    """Keep-both union for one conflicted strings.xml text.

    Returns (new_text, failures). Entries present on one side are kept; the same
    name with identical text on both sides collapses to one copy; the same name
    with different text (or differing non-string content) is a failure and the
    caller must not write the file. Non-conflicted input returns (text, [])."""
    if "<<<<<<<" not in text:
        return text, []
    failures = []
    parts = []
    last = 0
    for m in _CONFLICT_RE.finditer(text):
        parts.append(text[last:m.start()])
        ours, res_o = _string_entries(m.group("ours"))
        theirs, res_t = _string_entries(m.group("theirs"))
        if res_o.strip() != res_t.strip():
            failures.append(f"{rel}: non-string conflict content differs")
            parts.append(m.group(0))
            last = m.end()
            continue
        merged = []
        seen = set()
        for name, raw in list(ours.items()) + list(theirs.items()):
            if name in seen:
                continue
            seen.add(name)
            if name in ours and name in theirs and _entry_inner(ours[name]) != _entry_inner(theirs[name]):
                failures.append(f"{rel}: string '{name}' differs between conflict sides")
                continue
            merged.append(ours.get(name, theirs.get(name)))
        parts.append("\n".join(merged) + ("\n" if merged else ""))
        last = m.end()
    parts.append(text[last:])
    return "".join(parts), failures


def resolve_tree(root):
    """Resolve every conflicted values*/strings.xml under root. -> (resolved, unresolved, clean)."""
    root = Path(root)
    if not root.is_dir():
        raise CheckerIOError(f"missing root: {root}")
    resolved = unresolved = clean = 0
    for path in sorted(root.rglob("strings.xml")):
        if not path.parent.name.startswith("values"):
            continue
        try:
            text = path.read_text(encoding="utf-8")
        except OSError as e:
            raise CheckerIOError(f"unreadable file: {path}: {e}") from e
        if "<<<<<<<" not in text:
            clean += 1
            continue
        new_text, failures = resolve_conflicts_in_text(text, str(path.relative_to(root)))
        if failures:
            unresolved += 1
            for f in failures:
                print(f)
            continue
        path.write_text(new_text, encoding="utf-8")
        resolved += 1
        print(f"resolved {path.relative_to(root)}")
    print(f"resolve summary: resolved={resolved} unresolved={unresolved} clean={clean}")
    return resolved, unresolved, clean


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--root", default=".", help="tree root (default: .)")
    ap.add_argument(
        "--allowlist",
        default=None,
        help="allowlist path (default: scripts/locale_allowlist.txt "
        "relative to --root; missing default file means empty allowlist)",
    )
    ap.add_argument("--strict", action="store_true",
                    help="promote parity-extra warnings to failures")
    ap.add_argument("--json", action="store_true", help="emit JSON")
    ap.add_argument("--resolve-conflicts", action="store_true",
                    help="keep-both union resolver for conflicted values*/strings.xml trees "
                    "(same name with different text fails; resolved files are rewritten in place)")
    a = ap.parse_args(argv)
    if a.resolve_conflicts:
        try:
            _resolved, unresolved, _clean = resolve_tree(a.root)
        except CheckerIOError as e:
            print(f"error: {e}", file=sys.stderr)
            return 2
        return 1 if unresolved else 0
    try:
        findings, summary, stats = run(a.root, a.allowlist, a.strict)
    except CheckerIOError as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    if a.json:
        print(json.dumps(
            {
                "root": a.root,
                "strict": a.strict,
                "findings": findings,
                "summary": summary,
                "stats": stats,
            },
            indent=2,
            sort_keys=True,
        ))
    else:
        for f in findings:
            print(f"{f['path']}:{f['line']}: {f['rule']}: {f['message']}")
        by_rule = ", ".join(
            f"{k}={v}" for k, v in summary["by_rule"].items()
        )
        print(
            f"summary: failures={summary['failures']} "
            f"warnings={summary['warnings']} total={summary['total']}"
            + (f" by_rule: {by_rule}" if by_rule else "")
        )
    return 1 if summary["failures"] else 0


if __name__ == "__main__":
    sys.exit(main())
