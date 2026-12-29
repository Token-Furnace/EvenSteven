#!/usr/bin/env python3
"""Merge #489 slice A catalog partials and verify coverage.

Usage:
  python3 scripts/build_ui_catalog.py [--root .] [--check | --convert]

Merges docs/remote-api/partials/*.json (each {"area","base","entries":[...]})
into docs/remote-api/ui-catalog.json + generated ui-catalog.md, then verifies:
  * every entry has the required keys and a unique id (proposed testTag);
  * no partial cites a source line number; every ``path#`anchor```
    (codeRef/sourceRef/dataRef and any free text) resolves in the tree;
  * coverage: every interactive site in app/src/main Kotlin (the sites of
    check_testtags.py plus every other ``onClick =``) is named by its own
    anchor in codeRef/sourceRef/dataRef/*Also of some entry;
  * coverage: every R.string.* referenced from app/src/main Kotlin appears
    as a stringResource/contentDescriptionResource in the catalog.

Exit 1 on any validation or coverage failure; 2 on usage/IO error.
With --check, nothing is written (validation only).

Anchors (no line numbers, so moved code does not invalidate them):
  ``File.kt#`function|kind:name|signature```   one interactive site, the
      check_testtags fingerprint. Where a file has several sites with the
      same fingerprint, ``~tag=<testTag>`` (literal tag unique among them)
      or ``~N`` (N-th of them in file order) is appended.
  ``File.kt#`name```   a declaration (fun/class/object/property); cites
      code that is not an interactive site and never counts as coverage.
  ``File.xml#`name```   the element with that name / android:name.
An uncovered or unknown anchor error prints the anchor to paste.

--convert is for branches opened before anchors. Merge main, resolve the
code conflicts but leave the partials conflicted, then run
``python3 scripts/build_ui_catalog.py --convert``: it merges each conflicted
partial entry by entry (line numbers never count as a change) and rewrites
any remaining ``path:line`` ref as an anchor. ``git add`` the partials after.
"""

import argparse
import bisect
import contextlib
import io
import json
import re
import subprocess
import sys
from collections import Counter, defaultdict
from pathlib import Path

from check_testtags import FileChecker, mask_kotlin

REQUIRED = ["id", "parent", "kind", "role", "label", "states", "actions",
            "codePath", "codeRef", "dataSource", "dataRef", "enginePaths",
            "conditions", "sourceRef"]
PATH_PAT = r"[A-Za-z0-9_./-]+\.(?:kts|kt|xml)"
ANCHOR_RE = re.compile(r"(" + PATH_PAT + r")#`([^`]+)`")
# A source line number in any of the spellings the partials have used.
LINE_REF_RE = re.compile(
    r"\.(?:kts|kt|xml|java|cpp|c|h):\s?\d+|\(:\d+|\bat :\d+|\blines? \d{2,}")
OTHER_REF_RE = re.compile(r"(\.(?:java|cpp|c|h)):\d+(?:-\d+)?(?:\s*[,/]\s*:?\d+(?:-\d+)?)*")
# For --convert: `path:12`, `path:12-19,40`, then bare `:7` in the same string.
CONVERT_RE = re.compile(
    r"(?:(?P<path>" + PATH_PAT + r"):\s?|(?<=[(\s]):)"
    r"(?P<nums>\d+(?:-:?\d+)?(?:\s*[,/]\s*:?\d+(?:-\d+)?(?![\w.%]))*)")
# Interactive sites only: a clickable/combinedClickable MODIFIER call, or a
# named argument `onClick =`. A bare `.clickable` property read (e.g.
# node.clickable) and a local `val onClick = ...` declaration are not sites.
# String/comment contents are masked before matching (mask_kotlin).
ONCLICK_RE = re.compile(r"(?<!val )(?<!var )\bonClick\s*=(?!=)")
CALLEE_RE = re.compile(r"([A-Za-z_]\w*)\s*(?:<[^()]*>)?\s*$")
DECL_RE = re.compile(
    r"\b(fun|class|interface|object|val|var|typealias)\s+(?:<[^>]*>\s*)?"
    r"(?:[\w<>?]+\.)*([A-Za-z_]\w*)")
XML_NAME_RE = re.compile(r'\bname\s*=\s*"([^"]+)"')
STRING_RE = re.compile(r"R\.string\.([A-Za-z0-9_]+)")
COVERAGE_KEYS = ("codeRef", "sourceRef", "dataRef")


class Source:
    """Anchors available in one source file."""

    def __init__(self, rel, text):
        self.rel = rel
        self.lines = text.splitlines()
        self.sites = []  # (line, end_line, anchor, tag, argument text), file order
        self.symbols = {Path(rel).stem}
        if rel.endswith(".xml"):
            self.symbols.update(XML_NAME_RE.findall(text))
            return
        self.checker = FileChecker(rel, text)
        self.masked_lines = self.checker.masked.splitlines()
        self.decls = []  # (line, keyword, name, body_end_line)
        for m in DECL_RE.finditer(self.checker.masked):
            self.symbols.add(m.group(2))
            self.decls.append((self.checker.line_of(m.start()), m.group(1),
                               m.group(2), self._body_end(m)))
        self._find_sites()

    def _body_end(self, m):
        """Last line of a fun/class body, else the declaration's own line."""
        chk = self.checker
        if m.group(1) == "fun":
            for name, start, end in chk.funcs:
                if start == m.start():
                    return chk.line_of(end)
        elif m.group(1) in ("class", "object", "interface"):
            i, n = m.end(), len(chk.masked)
            while i < n:
                ch = chk.masked[i]
                if ch == "(":
                    i = chk.match[i]
                elif ch == "{":
                    return chk.line_of(chk.match[i])
                elif ch == "\n" and not chk.masked[i:].lstrip().startswith((":", "{")):
                    break
                i += 1
        return chk.line_of(m.start())

    def _find_sites(self):
        chk = self.checker
        found = [(f.pos, f.end, f.fingerprint, f.tag) for f in chk.check()]
        covered = set()
        for pos, end, _, _ in found:
            covered.add(chk.match[end] if end in chk.match else pos)
        for m in ONCLICK_RE.finditer(chk.masked):
            opening = chk.enclosing_call_open(m.start())
            if opening is None:
                region, pos, kind = (m.start(), m.end()), m.start(), "set:onClick"
            elif opening in covered:
                continue  # already one of check_testtags' sites
            else:
                callee = CALLEE_RE.search(chk.masked, 0, opening)
                region = (opening + 1, chk.match[opening])
                pos = callee.start() if callee else opening
                kind = f"call:{callee.group(1) if callee else '_'}"
                covered.add(opening)
            found.append((pos, region[1], chk.fingerprint(pos, kind, *region),
                          chk.applied_tag(*region)))
        found.sort(key=lambda f: f[0])
        groups = defaultdict(list)
        for f in found:
            groups[f[2]].append(f)
        for pos, end, fp, tag in found:
            group, anchor = groups[fp], fp
            if len(group) > 1:
                literal = tag and not tag.startswith("<")
                if literal and sum(g[3] == tag for g in group) == 1:
                    anchor = f"{fp}~tag={tag}"
                else:
                    anchor = f"{fp}~{[g[0] for g in group].index(pos) + 1}"
            self.sites.append((chk.line_of(pos), chk.line_of(end), anchor, tag,
                               chk.raw[pos:end]))

    def has(self, anchor):
        return anchor in self.symbols or any(anchor == s[2] for s in self.sites)

    # -- line number -> anchor (conversion only) -----------------------
    def anchor_for(self, line, last=None):
        if not 1 <= line <= len(self.lines):
            return None
        if self.rel.endswith(".xml"):
            for i in range(line - 1, -1, -1):
                m = XML_NAME_RE.search(self.lines[i])
                if m:
                    return m.group(1)
            return Path(self.rel).stem
        for wanted in (lambda s: s[0] == line, lambda s: s[0] <= line <= s[1],
                       lambda s: last is not None and line <= s[0] <= last):
            hits = [s for s in self.sites if wanted(s)]
            if hits:
                return min(hits, key=lambda s: s[1] - s[0])[2]
        return self.symbol_for(line)

    def symbol_for(self, line):
        def inside(at, keywords):
            hits = [d for d in self.decls
                    if d[1] in keywords and d[0] <= at <= d[3] and d[3] > d[0]]
            return min(hits, key=lambda d: d[3] - d[0]) if hits else None

        # A ref on a comment/annotation means the declaration below it.
        at = line
        while at < len(self.masked_lines) and (
                not self.masked_lines[at - 1].strip()
                or self.masked_lines[at - 1].lstrip().startswith("@")):
            at += 1
        for d in self.decls:
            if d[0] == at and (d[1] not in ("val", "var") or not inside(at, ("fun",))):
                return d[2]
        hit = inside(at, ("fun",)) or inside(at, ("class", "object", "interface"))
        if hit:
            return hit[2]
        before = [d for d in self.decls if d[0] <= at]
        return before[-1][2] if before else Path(self.rel).stem


def git(root, *args):
    """git stdout, or None where it fails (not a repository, no such path)."""
    proc = subprocess.run(["git", "-C", str(root), *args],
                          capture_output=True, text=True, errors="replace")
    return proc.stdout if proc.returncode == 0 else None


class Tree:
    """Sources of the working tree, or of the commit ``rev``."""

    def __init__(self, root, rev=None):
        self.root = root
        self.rev = rev
        self.cache = {}
        self.names = None

    def source(self, rel):
        if rel not in self.cache:
            f = self.root / rel
            if self.rev:
                text = git(self.root, "show", f"{self.rev}:{rel}")
            else:
                text = f.read_text(errors="ignore") if f.is_file() else None
            self.cache[rel] = None if text is None else Source(rel, text)
        return self.cache[rel]

    def full_path(self, rel):
        """A bare file name, or a moved file, found by its unique name."""
        if self.source(rel):
            return rel
        if self.names is None:
            self.names = defaultdict(list)
            listed = (git(self.root, "ls-tree", "-r", "--name-only", self.rev).splitlines()
                      if self.rev else
                      [f.relative_to(self.root).as_posix() for f in self.root.rglob("*.kt")])
            for name in listed:
                if name.endswith(".kt") and "build" not in Path(name).parts:
                    self.names[Path(name).name].append(name)
        hits = self.names.get(Path(rel).name, [])
        return hits[0] if len(hits) == 1 else rel


def walk_strings(value, fn):
    """Apply fn to every string in a JSON value; returns the new value."""
    if isinstance(value, str):
        return fn(value)
    if isinstance(value, list):
        return [walk_strings(v, fn) for v in value]
    if isinstance(value, dict):
        return {k: walk_strings(v, fn) for k, v in value.items()}
    return value


def strings_of(value):
    found = []
    walk_strings(value, lambda s: found.append(s) or s)
    return found


def is_coverage_key(key):
    return key in COVERAGE_KEYS or key.endswith("Also")


def own_site(src, entry, anchor):
    """Prefer a site that identifies the entry over a possibly drifted line.

    A unique site tagged with the entry id wins; else, for an entry with
    actions whose line-picked site does not name its label string, the one
    site whose arguments do.
    """
    tagged = [s for s in src.sites if s[3] == entry.get("id")]
    if len(tagged) == 1:
        return tagged[0][2]
    res = STRING_RE.findall(str((entry.get("label") or {}).get("stringResource")))
    if not res or not entry.get("actions"):
        return anchor
    named = [s for s in src.sites if f"R.string.{res[0]})" in s[4]]
    if len(named) == 1 and all(s[2] != anchor for s in named):
        return named[0][2]
    return anchor


# "(line 9)", "at :202", "(:30-38)" in free text: nothing to anchor, drop it.
PROSE_LINE_RE = re.compile(
    r"\s*\((?:lines? |:)\d+(?:-:?\d+)?\)|\s+at (?:line |:)\d+(?:-:?\d+)?")


def convert_data(tree, datas):
    """Rewrite path:line refs as anchors, in place; returns a list of problems.

    Coverage is preserved as the old +/-8 rule judged it: a site no ref
    now names is added to the codeRefAlso of the entry whose old line ref
    was closest within 8 lines. Review those: proximity is a guess.
    """
    problems = []
    old_refs = defaultdict(list)  # rel -> [(line, rank, order, entry)]
    order = 0
    for data in datas:
        for e in data.get("entries", []):
            eid = e.get("id", "?")
            order += 1
            for key in list(e):
                def rewrite(text, key=key):
                    current = [None]
                    written = [None]

                    def one(m):
                        if m.group("path"):
                            written[0] = m.group("path")
                            current[0] = tree.full_path(written[0])
                        rel = current[0]
                        if rel is None:
                            return m.group(0)
                        src = tree.source(rel)
                        # A moved file or a line past the end: the old
                        # number says nothing, so cite the file only.
                        stale = src and rel != written[0] and "/" in written[0]
                        anchors = []
                        for a, b in re.findall(r"(\d+)(?:-:?(\d+))?", m.group("nums")):
                            anchor = src and src.anchor_for(int(a), int(b) if b else None)
                            if src and (stale or not anchor):
                                anchor = Path(rel).stem
                                print(f"stale ref, file-level anchor: {eid}: {key}: "
                                      f"{written[0]}:{a} -> {rel}")
                            if not anchor:
                                problems.append(f"{eid}: {key}: cannot convert {rel}:{a}")
                                return m.group(0)
                            if is_coverage_key(key):
                                rank = 0 if key.startswith("codeRef") else 1
                                old_refs[rel].append((int(a), rank, order, e))
                            if key == "codeRef" and not anchors:
                                anchor = own_site(src, e, anchor)
                            if anchor not in anchors:
                                anchors.append(anchor)
                        return ", ".join(f"{rel}#`{x}`" for x in anchors)

                    # Native files have no anchors: cite the file alone.
                    text = OTHER_REF_RE.sub(r"\1", PROSE_LINE_RE.sub("", text))
                    return CONVERT_RE.sub(one, text)

                e[key] = walk_strings(e[key], rewrite)

    cited = defaultdict(set)
    for data in datas:
        for e in data.get("entries", []):
            for key, value in e.items():
                if is_coverage_key(key):
                    for text in strings_of(value):
                        for rel, anchor in ANCHOR_RE.findall(text):
                            cited[rel].add(anchor)
    attached = 0
    for rel in sorted(old_refs):
        for line, _, anchor, *_ in tree.source(rel).sites:
            if anchor in cited[rel]:
                continue
            near = [(abs(line - c), rank, n, e) for c, rank, n, e in old_refs[rel]
                    if abs(line - c) <= 8]
            if not near:
                continue  # --check reports it
            e = min(near, key=lambda x: x[:3])[3]
            also = e.get("codeRefAlso", [])
            also = [also] if isinstance(also, str) else also
            e["codeRefAlso"] = also + [f"{rel}#`{anchor}`"]
            cited[rel].add(anchor)
            attached += 1
            print(f"attached by proximity: {e.get('id')}: {rel}:{line} #`{anchor}`")

    print(f"converted; {attached} site(s) attached by proximity")
    return problems


def shape(value):
    """A value with every source ref and line number blanked, for comparing."""
    text = json.dumps(value, sort_keys=True, ensure_ascii=False)
    text = ANCHOR_RE.sub("@", PROSE_LINE_RE.sub("", text))
    text = OTHER_REF_RE.sub(r"\1", CONVERT_RE.sub("@", text))
    text = re.sub(r" \(\d{3}(?:-\d+)?(?:, ?\d{3}(?:-\d+)?)*\)| at \d{3}(?:-\d+)?", "", text)
    return re.sub(r"@(?:, ?@)*", "@", text)


def merge_entry(tree, base, ours, theirs):
    """Three-way merge of one entry; line numbers never count as a change.

    Returns the entry and a note for everything a side wrote that was dropped.
    """
    def resolves(value):
        refs = [r for t in strings_of(value) for r in ANCHOR_RE.findall(t)]
        return all(tree.source(rel) and tree.source(rel).has(a) for rel, a in refs)

    def brief(v):
        text = "(removed)" if v is missing else json.dumps(v, ensure_ascii=False)
        return text if len(text) <= 160 else text[:157] + "..."

    merged, notes = {}, []
    missing = object()  # an explicit null is a value and must survive
    for key in list(theirs) + [k for k in ours if k not in theirs]:
        b, o, t = (side.get(key, missing) for side in (base, ours, theirs))
        if key == "codeRefAlso":
            cited = [x for v in (t, o) if v is not missing and v
                     for x in ([v] if isinstance(v, str) else v)]
            both = [x for x in cited if resolves(x)]
            notes += [f"ref removed on one side, kept: {key}: {x}" for x in dict.fromkeys(both)
                      if x in strings_of("" if b is missing else b)
                      and any(x not in strings_of("" if v is missing else v) for v in (o, t))]
            notes += [f"stale ref dropped: {key}: {x}"
                      for x in dict.fromkeys(cited) if x not in both]
            if both:
                merged[key] = list(dict.fromkeys(both))
            continue
        def look(v):
            return "" if v is missing else shape(v)

        def refs(v):
            return set() if v is missing else {
                r for text in strings_of(v) for r in ANCHOR_RE.findall(text)}

        noted = len(notes)
        ours_changed = look(o) != look(b)
        theirs_changed = look(t) != look(b)
        if ours_changed and not theirs_changed:
            value = o
        elif ours_changed and look(o) != look(t):
            value = o
            notes.append(f"both sides changed: {key}: kept {brief(o)}, dropped {brief(t)}")
        elif (is_coverage_key(key) and t is not missing and o is not missing
              and not resolves(t) and resolves(o)):
            value = o  # this branch changed the cited control
            notes.append(f"stale ref dropped: {key}: kept {brief(o)}, dropped {brief(t)}")
        else:
            value = t
        lost = t if value is o else o
        if is_coverage_key(key) and len(notes) == noted and refs(lost) not in (refs(b), refs(value)):
            notes.append(f"changed ref dropped: {key}: kept {brief(value)}, dropped {brief(lost)}")
        if value is not missing:
            merged[key] = value
    return merged, notes


def merge_partial(tree, base, ours, theirs):
    """Merge one partial entry by entry, keyed on id."""
    b, o, t = ({e.get("id"): e for e in d.get("entries", [])} for d in (base, ours, theirs))
    order = list(t)
    previous = None
    for eid in o:  # keep this branch's new entries next to their neighbour
        if eid not in t:
            order.insert(order.index(previous) + 1 if previous in order else len(order), eid)
        previous = eid
    entries = []
    for eid in order:
        if eid in o and eid in t:
            entry, notes = merge_entry(tree, b.get(eid, {}), o[eid], t[eid])
            for note in notes:
                print(f"{eid}: {note}")
        else:
            side = o if eid in o else t
            if eid in b and shape(side[eid]) == shape(b[eid]):
                continue  # deleted on the other side
            if eid in b:
                print(f"{eid}: deleted on one side, changed on the other: kept; "
                      "delete it by hand if its control is gone")
            entry = side[eid]
        entries.append(entry)
    return {**theirs, "entries": entries}


def write_partial(path, data, like):
    """Write data with the JSON style of the text ``like``; skip no-op writes."""
    old = json.loads(like)
    ascii_only = json.dumps(old, indent=2, ensure_ascii=True) + "\n" == like
    new = json.dumps(data, indent=2, ensure_ascii=ascii_only) + "\n"
    if not path.is_file() or path.read_text() != new and (data != old or "<<<<<<<" in path.read_text()):
        path.write_text(new)


def convert(root, partials):
    """--convert: rewrite line refs; finish a conflicted merge of partials."""
    tree = Tree(root)
    listed = git(root, "ls-files", "-u", "--", "docs/remote-api/partials") or ""
    conflicted = sorted({line.split("\t", 1)[1] for line in listed.splitlines()})
    problems = []
    merged = {}
    if conflicted:
        # Either side may still have line refs (whichever branch predates
        # anchors). They point into that commit, not into the merged tree.
        def side(rev):
            names = git(root, "ls-tree", "-r", "--name-only", rev,
                        "docs/remote-api/partials").split()
            raws = {n: git(root, "show", f"{rev}:{n}") for n in names}
            datas = {n: json.loads(r) for n, r in raws.items()}
            old = any(LINE_REF_RE.search(r) for r in raws.values())
            if old:
                problems.extend(convert_data(Tree(root, rev), list(datas.values())))
            return raws, datas, old

        ours, theirs = side("HEAD"), side("MERGE_HEAD")
        # The already-anchored side is the maintained one; its refs win.
        branch, main_side = (theirs, ours) if theirs[2] and not ours[2] else (ours, theirs)
        # Not stage 1: with several merge bases it holds conflict markers.
        fork = (git(root, "merge-base", "HEAD", "MERGE_HEAD") or "").strip()
        # Converted like the sides, so that a ref either side changed shows.
        kept_problems = list(problems)
        with contextlib.redirect_stdout(io.StringIO()):
            bases = side(fork)[1] if fork else {}
        problems[:] = kept_problems
        for name in conflicted:
            if name not in ours[1] or name not in theirs[1]:
                problems.append(f"{name}: deleted on one side; resolve by hand")
                continue
            merged[name] = merge_partial(tree, bases.get(name, {}),
                                         branch[1][name], main_side[1][name])
            write_partial(root / name, merged[name], main_side[0][name])
        print(f"merged {len(merged)} conflicted partial(s); check them, then git add")
    rest = [p for p in partials if p.relative_to(root).as_posix() not in conflicted]
    raws = [p.read_text() for p in rest]
    datas = [json.loads(r) for r in raws]
    if any(LINE_REF_RE.search(r) for r in raws):
        problems += convert_data(tree, datas)
        for p, raw, data in zip(rest, raws, datas):
            write_partial(p, data, raw)
    return problems


def check_refs(tree, entries):
    """Every anchor resolves and no line number is left; returns (errors, cited)."""
    errors = []
    cited = defaultdict(set)  # rel -> anchors that count for coverage
    for e in entries:
        eid = e.get("id", "?")
        for k in COVERAGE_KEYS:
            if not ANCHOR_RE.search(str(e.get(k, ""))):
                errors.append(f"{eid}: bad {k} {e.get(k)!r}")
        for key, value in e.items():
            for text in strings_of(value):
                m = LINE_REF_RE.search(text)
                if m:
                    errors.append(f"{eid}: {key}: line number ref {m.group(0)} "
                                  "(run scripts/build_ui_catalog.py --convert)")
                for rel, anchor in ANCHOR_RE.findall(text):
                    src = tree.source(rel)
                    if src is None:
                        errors.append(f"{eid}: {key} file missing {rel}")
                    elif not src.has(anchor):
                        errors.append(f"{eid}: {key} {rel}: no anchor `{anchor}`")
                    elif is_coverage_key(key):
                        cited[rel].add(anchor)
    return errors, cited


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--root", default=".")
    mode = ap.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true")
    mode.add_argument("--convert", action="store_true",
                      help="rewrite path:line refs in the partials as anchors")
    args = ap.parse_args(argv)
    root = Path(args.root)
    if not root.is_dir():
        print(f"error: root {root} not a directory", file=sys.stderr)
        return 2
    partial_dir = root / "docs/remote-api/partials"
    if not partial_dir.is_dir():
        print(f"error: {partial_dir} missing", file=sys.stderr)
        return 2
    problems = []
    if args.convert:
        try:
            problems = convert(root, sorted(partial_dir.glob("*.json")))
        except (OSError, ValueError) as e:
            print(f"error: {e}", file=sys.stderr)
            return 2
        args.check = True  # then validate what the conversion produced

    errors = list(problems)
    entries = []
    areas = []
    for p in sorted(partial_dir.glob("*.json")):
        try:
            data = json.loads(p.read_text())
        except (OSError, json.JSONDecodeError) as e:
            print(f"error: {p}: {e}", file=sys.stderr)
            return 2
        areas.append({"area": data.get("area", p.stem),
                      "entries": len(data.get("entries", []))})
        for e in data.get("entries", []):
            e = dict(e)
            e.setdefault("area", data.get("area", p.stem))
            entries.append(e)

    ids = Counter(e.get("id") for e in entries)
    for dup, n in sorted(ids.items()):
        if dup and n > 1:
            errors.append(f"duplicate id {dup!r} x{n}")
    if None in ids:
        errors.append(f"{ids[None]} entries missing id")

    catalog_strings = set()
    for e in entries:
        for k in REQUIRED:
            if k not in e:
                errors.append(f"{e.get('id', '?')}: missing key {k}")
        label = e.get("label") or {}
        # Any label sub-field naming a string resource counts (subtitle,
        # hint, helper text, dialog title, ...), not just the main label.
        stack = [(None, label)]
        while stack:
            key, cur = stack.pop()
            if isinstance(cur, dict):
                stack.extend(cur.items())
            elif isinstance(cur, list):
                stack.extend((key, c) for c in cur)
            elif isinstance(cur, str):
                catalog_strings.update(STRING_RE.findall(cur))
                if key and "esource" in str(key) and re.fullmatch(r"[a-z][a-z0-9_]*", cur):
                    catalog_strings.add(cur)

    tree = Tree(root)
    try:
        ref_errors, cited = check_refs(tree, entries)
    except ValueError as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    errors.extend(ref_errors)

    # Coverage: interactive sites and string refs in app Kotlin.
    app_kt = sorted((root / "app/src/main").rglob("*.kt"))
    app_kt.extend(sorted((root / "app/src/visualVoicemailOn").rglob("*.kt")))
    if not app_kt:
        print("error: no app Kotlin sources", file=sys.stderr)
        return 2
    uncovered_sites = []
    code_strings = set()
    for f in app_kt:
        rel = f.relative_to(root).as_posix()
        text = f.read_text(errors="ignore")
        for line in text.splitlines():
            code_strings.update(STRING_RE.findall(line))
        try:
            src = tree.source(rel)
        except ValueError as e:
            print(f"error: {rel}: {e}", file=sys.stderr)
            return 2
        for line, _, anchor, *_ in src.sites:
            if anchor not in cited.get(rel, ()):
                uncovered_sites.append(f"{rel}:{line}: add {rel}#`{anchor}`")
    uncovered_strings = sorted(code_strings - catalog_strings)

    for s in uncovered_sites:
        errors.append(f"uncovered interactive site {s}")
    for s in uncovered_strings:
        errors.append(f"uncovered string resource R.string.{s}")

    catalog = {
        "$schema": "../api-schema.json#/definitions/uiCatalog",
        "issue": "WikiSteve/EvenSteven#489",
        "slice": "A",
        "base": "fb3000b7 (origin/main at catalog start)",
        "areas": areas,
        "entryCount": len(entries),
        "entries": sorted(entries, key=lambda e: (str(e.get("parent")), str(e.get("id")))),
    }
    print(f"entries={len(entries)} areas={len(areas)} "
          f"interactiveSites={'covered' if not uncovered_sites else len(uncovered_sites)} "
          f"strings={len(code_strings)} uncoveredStrings={len(uncovered_strings)} "
          f"errors={len(errors)}")
    for a in areas:
        print(f"  {a['area']}: {a['entries']}")
    for e in errors[:200]:
        print(f"ERROR: {e}")
    if len(errors) > 200:
        print(f"ERROR: ... and {len(errors) - 200} more")

    if not args.check and not errors:
        out_dir = root / "docs/remote-api"
        (out_dir / "ui-catalog.json").write_text(
            json.dumps(catalog, indent=2, ensure_ascii=False) + "\n")
        md = ["# EvenSteven UI catalog (#489 slice A, generated)",
              "",
              "Generated by `scripts/build_ui_catalog.py` from "
              "`docs/remote-api/partials/*.json`. Do not edit by hand.",
              f"Entries: {len(entries)}",
              ""]
        by_parent = defaultdict(list)
        for e in catalog["entries"]:
            by_parent[str(e.get("parent"))].append(e)
        for parent in sorted(by_parent):
            md.append(f"## {parent}")
            md.append("")
            md.append("| id (testTag) | kind/role | label | actions | engine parity |")
            md.append("|---|---|---|---|---|")
            for e in by_parent[parent]:
                lab = e.get("label") or {}
                txt = lab.get("stringResource") or lab.get("text") or ""
                md.append(f"| `{e.get('id')}` | {e.get('kind')}/{e.get('role')} | "
                          f"{txt} | {', '.join(e.get('actions') or [])} | "
                          f"{(e.get('enginePaths') or {}).get('parity', '')} |")
            md.append("")
        (out_dir / "ui-catalog.md").write_text("\n".join(md))
        print("wrote docs/remote-api/ui-catalog.json and ui-catalog.md")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
