#!/usr/bin/env python3
"""Static no-splits guard for EvenSteven (#1299, owner rule 25 Dec).

OWNER RULE (25 Dec) "no more splits", "one single main": one main, one build
for Play/GitHub/S25/S20. No new flavor, build type, build property or
long-lived branch. Allowed differences: remoteControl switch (off by
default), what F-Droid rules force, CI-only checks that publish nothing.
A phone that cannot do a feature shows it greyed out at run time.

The guard is lexical and read-only (no Gradle invocation). It scans the
switch-like mechanisms in build files and CI wiring and fails when a name
appears that no section below allows, or when a listed entry has no detected
use any more (an unused entry fails: the list can only shrink).

Scanned (under --root, default repo root like check_dep_guard.py):
  **/*.gradle.kts, **/*.gradle, **/gradle.properties,
  .github/workflows/*.yml, fdroid/org.evensteven.phone.yml,
  .github/fdroid/config.yml

Detected mechanisms:
  * property names from gradleProperty/findProperty/hasProperty/
    project.property string-literal calls (all call shapes);
  * -P<name> tokens in workflow yaml;
  * flavorDimensions names, dimension assignments, productFlavors names;
  * buildTypes names (built-in debug/release are exempt constants);
  * gradle.properties keys outside STANDARD prefix exemptions
    (org.gradle., android., kotlin., java., systemProp.);
  * System.getenv / System.getProperty names in build files.

Exit codes: 0 clean, 1 VIOLATIONs, 2 usage/bad root (mirrors check_dep_guard).
"""

import argparse
import pathlib
import re
import sys
from pathlib import Path

STANDARD_PREFIXES = ("org.gradle.", "android.", "kotlin.", "java.", "systemProp.")
# Toolchain environment names that are exempt wherever they are read.
TOOLCHAIN_ENV = {"ANDROID_HOME", "ANDROID_NDK_HOME", "JAVA_HOME"}
# CI runner temp dir: .github/ci/*.init.gradle stage test maven repos from it.
# Owner rule allows "CI-only checks that publish nothing"; the recipe
# scanignores these init scripts as not shipped.
CI_ONLY_ENV = {"RUNNER_TEMP"}
BUILTIN_BUILD_TYPES = {"debug", "release"}

# Adding an ALLOWED entry requires the owner's words quoted in the PR text;
# enforcement is review-side (see section header comment below).
OWNER_RULE_QUOTE = (
    'OWNER RULE (25 Dec) "no more splits", "one single main" -- one main, '
    "one build for Play/GitHub/S25/S20; no new flavor, build type, build "
    "property or long-lived branch; allowed differences: remoteControl "
    "switch (off by default), what F-Droid rules force, CI-only checks that "
    "publish nothing; a phone that cannot do a feature shows it greyed out at "
    "run time."
)

# ---------------------------------------------------------------------------
# Sections. An entry here is a switch-like mechanism name. A detected name in
# NO section is a VIOLATION; an entry with ZERO detected uses fails too, so a
# list entry can only shrink with the mechanism it names.
#
# ALLOWED: permanent allowances, each backed by owner words (quote above).
# Adding an entry here requires owner words quoted in the PR.
# ---------------------------------------------------------------------------
ALLOWED = {
    # Owner rule allowed difference: remoteControl switch (off by default);
    # runtime marker switch, not a build split.
    "remoteControl": "owner rule: remoteControl switch off by default",
    # Owner rule allowed difference: what F-Droid rules force.
    "fdroid": "owner rule: what F-Droid rules force",
    # Owner rule: one build per lane keeps the release abi-split leg.
    "abiSplits": "owner rule allowed-differences sentence (release leg)",
    # Build identity, not a split: overridable commit sha/epoch/suffix.
    "buildSha": "build identity override, not a split",
    "buildCommitTime": "build identity override, not a split",
    "versionSuffix": "commit suffix opt-out (-PversionSuffix=off), not a split",
    # Issue #25 engine-free build: presence switch kept by owner rule.
    "engineFree": "issue #25 engine-free presence switch (owner rule keeps)",
    # Standalone shell build: -PshellOnly presence switch kept by owner rule.
    "shellOnly": "standalone shell presence switch (owner rule keeps)",
}

# ---------------------------------------------------------------------------
# REMOVE_IN_1299: arch-split PR2 removes these switches together with their
# uses; the entries go with them (unused-entry rule enforces the shrink).
# ---------------------------------------------------------------------------
REMOVE_IN_1299 = {
    "googlePush": "PR2 removes switch+module gating; entry drops with property",
    "withoutEmbeddedTailscale": "PR2 removes switch+CI legs; entry drops with property",
    "fdroidWithoutAmr": "PR2 removes switch+recipe leg; entry drops with property",
    "baresipNative": "PR2 removes switch+packaging+CI+docs; engine source/Settings entry stay (media popup #1300)",
    "npuCaptions": "captions from #1281 per owner brief REMOVE-IN-#1299 list; captions clean-up PR removes; entry drops with property",
}

# ---------------------------------------------------------------------------
# TEMPORARY: owned switches that still gate today; each drops when its owner
# removes the mechanism (unused-entry rule enforces the shrink).
# ---------------------------------------------------------------------------
TEMPORARY = {
    "smsRoleProof": "play-build owned proof flavor switch",
    "smsProofShip": "play-build owned ship switch (requires smsRoleProof)",
    "smsRoleScope": "play-build owned flavor dimension",
    "linphoneTapNative": "#834 opt-in Linphone PCM tap native payload",
    "moonshineEngine": "#834 Moonshine captions engine opt-in",
    "moonshineEmulatorAbi": "#834 Moonshine emulator x86_64 lab leg",
    "moonshineModelsDir": "#834 Moonshine model staging dir for lab builds",
    "mlkitEngine": "captions helper removes with captions engines (PR ~08:30Z 25 Dec); entry drops when property gone",
    "nemotronSherpaAar": "captions NPU lab fail-fast guard kept until code removal (K23 comment app/build.gradle.kts:158-165, #1281); entry drops when guard gone",
    "nemotronNpuLibs": "captions NPU lab fail-fast guard kept until code removal (K23 comment app/build.gradle.kts:158-165, #1281); entry drops when guard gone",
}

ALL_SECTIONS = (ALLOWED, REMOVE_IN_1299, TEMPORARY)


def section_of(name):
    for section in ALL_SECTIONS:
        if name in section:
            return section
    return None


PROPERTY_CALL_RES = [
    re.compile(r"\bgradleProperty\(\s*[\"']([\w.\-]+)[\"']"),
    re.compile(r"\bfindProperty\(\s*[\"']([\w.\-]+)[\"']"),
    re.compile(r"\bhasProperty\(\s*[\"']([\w.\-]+)[\"']"),
    re.compile(r"\bproject\s*\.\s*property\(\s*[\"']([\w.\-]+)[\"']"),
]
SYSTEM_PROP_RES = [
    re.compile(r"\bSystem\s*\.\s*getenv\(\s*[\"']([\w.\-]+)[\"']", re.IGNORECASE),
    re.compile(r"\bSystem\s*\.\s*getProperty\(\s*[\"']([\w.\-]+)[\"']", re.IGNORECASE),
    re.compile(r"\bsystemProperty\(\s*[\"']([\w.\-]+)[\"']"),
    re.compile(r"\benvironmentVariable\(\s*[\"']([\w.\-]+)[\"']"),
]
P_FLAG_RES = [
    re.compile(r"(?:^|\s)\-P([A-Za-z0-9_.\-]+)"),
]
FLAVOR_DIM_RES = [
    re.compile(r"\bflavorDimensions\s*\+?=\s*[\"']([\w.\-]+)[\"']"),
    re.compile(r"\bflavorDimensions\(\s*[\"']([\w.\-]+)[\"']"),
    re.compile(r"\bdimension\s*=\s*[\"']([\w.\-]+)[\"']"),
]
CREATE_RES = re.compile(r"\bcreate\(\s*[\"']([\w.\-]+)[\"']\s*\)")
GETBYNAME_RES = re.compile(r"\bgetByName\(\s*[\"']([\w.\-]+)[\"']\s*\)")
BLOCK_NAME_RES = re.compile(r"(?:[{;}\n]|^)\s*([A-Za-z][\w.\-]*)\s*\{")
BLOCK_KEYWORDS = {
    "if", "else", "try", "catch", "finally", "do", "while", "for",
    "when", "synchronized", "init", "get", "set",
}


def brace_region(text, start):
    """Return (begin,end) of the {...} region starting at text[start] == '{'."""
    depth = 0
    i = start
    while i < len(text):
        c = text[i]
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return start, i + 1
        i += 1
    return start, len(text)


def collect_gradle_file(path, evidence):
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return
    for lineno, line in enumerate(text.splitlines(), 1):
        for rx in PROPERTY_CALL_RES:
            for m in rx.finditer(line):
                evidence.setdefault(m.group(1), []).append(
                    (str(path), lineno, "property-read"))
        for rx in SYSTEM_PROP_RES:
            for m in rx.finditer(line):
                name = m.group(1)
                evidence.setdefault(name, []).append(
                    (str(path), lineno, "system-env-read"))
        for rx in FLAVOR_DIM_RES:
            for m in rx.finditer(line):
                evidence.setdefault(m.group(1), []).append(
                    (str(path), lineno, "flavor-dimension"))
    # productFlavors region
    for m in re.finditer(r"\bproductFlavors\s*\{", text):
        begin = text.index("{", m.start())
        r0, r1 = brace_region(text, begin)
        region = text[r0:r1]
        for fm in CREATE_RES.finditer(region):
            # line number approx: count newlines before match
            ln = text.count("\n", 0, r0 + fm.start()) + 1
            evidence.setdefault(fm.group(1), []).append(
                (str(path), ln, "product-flavor"))
    # buildTypes region
    for m in re.finditer(r"\bbuildTypes\s*\{", text):
        begin = text.index("{", m.start())
        r0, r1 = brace_region(text, begin)
        region = text[r0:r1]
        region_lines = region.splitlines()
        for bl in region_lines:
            for gm in GETBYNAME_RES.finditer(bl):
                evidence.setdefault(gm.group(1), []).append(
                    (str(path), text.count("\n", 0, r0) + region_lines.index(bl) + 1, "build-type"))
        offset = text.count("\n", 0, r0)
        for im in BLOCK_NAME_RES.finditer(region):
            nm = im.group(1)
            if nm in BLOCK_KEYWORDS:
                continue
            ln = offset + region[: im.start()].count("\n") + 1
            evidence.setdefault(nm, []).append(
                (str(path), ln, "build-type"))


def collect_gradle_properties(path, evidence):
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return
    for lineno, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if "=" not in line:
            continue
        key = line.split("=", 1)[0].strip()
        if not key:
            continue
        if key.startswith(STANDARD_PREFIXES):
            continue
        evidence.setdefault(key, []).append((str(path), lineno, "gradle-properties-key"))


def collect_workflow(path, evidence):
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return
    for lineno, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        if stripped.startswith("#"):
            continue
        # drop trailing // comment before token scan
        code = line.split(" #")[0] if " #" in line else line
        for rx in P_FLAG_RES:
            for m in rx.finditer(code):
                token = m.group(1)
                name = token.split("=", 1)[0]
                evidence.setdefault(name, []).append(
                    (str(path), lineno, "workflow-P-flag"))


def scanned_files(root):
    root = Path(root)
    files = []
    for pattern in ("*.gradle.kts", "*.gradle"):
        for p in root.rglob(pattern):
            parts = p.relative_to(root).parts
            if "build" in parts[:-1] or ".git" in parts:
                continue
            files.append(p)
    for p in root.rglob("gradle.properties"):
        parts = p.relative_to(root).parts
        if "build" in parts[:-1] or ".git" in parts:
            continue
        files.append(p)
    wf_dir = root / ".github" / "workflows"
    if wf_dir.is_dir():
        files.extend(sorted(wf_dir.glob("*.yml")))
    recipe = root / "fdroid" / "org.evensteven.phone.yml"
    if recipe.is_file():
        files.append(recipe)
    fdconfig = root / ".github" / "fdroid" / "config.yml"
    if fdconfig.is_file():
        files.append(fdconfig)
    return files


def detect(root):
    evidence = {}
    for path in scanned_files(root):
        name = path.name
        if name.endswith(".gradle.kts") or name.endswith(".gradle"):
            collect_gradle_file(path, evidence)
        if name == "gradle.properties":
            collect_gradle_properties(path, evidence)
        if name.endswith(".yml"):
            collect_workflow(path, evidence)
    return evidence


def env_name_exempt(name):
    if name in TOOLCHAIN_ENV or name in CI_ONLY_ENV:
        return True
    if name.startswith(STANDARD_PREFIXES):
        return True
    if name.startswith("java."):
        return True
    return False



def check_tree(root):
    violations = []
    notes = []
    evidence = detect(root)
    # Exempt toolchain / CI-runner environment reads never become switch names.
    for name in list(evidence):
        kept = [(f, ln, cat) for (f, ln, cat) in evidence[name]
                if not (cat == "system-env-read" and env_name_exempt(name))]
        if kept:
            evidence[name] = kept
        else:
            del evidence[name]
    detected = set(evidence)
    for name in sorted(detected):
        section = section_of(name)
        if section is None and name not in BUILTIN_BUILD_TYPES:
            first = evidence[name][0]
            violations.append(
                f"VIOLATION {first[0]}:{first[1]} switch-like name {name!r} "
                f"({first[2]}) is in no section")
    for section in ALL_SECTIONS:
        for name in sorted(section):
            uses = evidence.get(name)
            if uses:
                continue
            witness = ALLOWED_DIFFERENCE_WITNESSES.get(name)
            if witness and witness(root):
                continue
            violations.append(
                f"VIOLATION unused section entry {name!r} has zero detected uses "
                f"in scanned files (list can only shrink)")
    return violations, notes, evidence


ALLOWED_DIFFERENCE_WITNESSES = {
    # remoteControl switch = marker file `files/remote-control/enabled` + the
    # opt-in wiring (owner rule: allowed difference, off by default).
    "remoteControl": lambda root: _witness_remote_control(root),
    # fdroid = the F-Droid channel itself (recipe + CI job + metadata dir):
    # allowed difference "what F-Droid rules force", not a build property.
    "fdroid": lambda root: _witness_fdroid(root),
}


def _witness_remote_control(root):
    try:
        hit = (pathlib.Path(root) / "files/remote-control/enabled").read_text(
            errors="replace")
    except OSError:
        hit = None
    if hit is not None:
        return True
    for sub in ("app/src/main", "core"):
        p = pathlib.Path(root) / sub
        if not p.is_dir():
            continue
        for f in p.rglob("*.kt"):
            if "/src/test/" in str(f) or f.suffix != ".kt":
                continue
            try:
                t = f.read_text(errors="replace")
            except OSError:
                continue
            if "RemoteControl" in t and "files/remote-control" in t:
                return True
    return False


def _witness_fdroid(root):
    recipe = (pathlib.Path(root) / "fdroid/org.evensteven.phone.yml").is_file()
    meta = (pathlib.Path(root) / ".github/fdroid/config.yml").is_file()
    try:
        w = (pathlib.Path(root) / ".github/workflows/android-ci.yml").read_text(
            errors="replace")
    except OSError:
        w = None
    job = bool(w and re.search(r"^\s*fdroid:\s*$", w, re.M))
    # The channel is the recipe; metadata + job id alone are stubs.
    return recipe or (meta and job)


def main(argv=None):
    print(OWNER_RULE_QUOTE)
    ap = argparse.ArgumentParser(
        description="Static no-splits guard (#1299 owner rule 25 Dec)")
    ap.add_argument("root", nargs="?", default=".",
                    help="checkout root (default '.')")
    a = ap.parse_args(argv)
    root = Path(a.root)
    if not root.is_dir():
        print(f"no-splits: ERROR root not a directory: {root}", file=sys.stderr)
        return 2
    violations, notes, evidence = check_tree(root)
    print(f"no-splits: root={root}")
    print(f"no-splits: detected switch-like names: "
          f"{', '.join(sorted(evidence)) or '(none)'}")
    for note in notes:
        print(note)
    for v in violations:
        print(v)
    if violations:
        print(f"no-splits: FAIL {len(violations)} violation(s)")
        return 1
    print("no-splits: PASS 0 violations")
    return 0


if __name__ == "__main__":
    sys.exit(main())
