#!/usr/bin/env python3
"""Boundary check for :engine-linphone (#22 slice: engine module extraction).

The Linphone engine moved out of app/src/engineFull into this android-library
module: provider + ServiceLoader registration are module-side, the SDK AAR is
declared here behind the engineFree-absence guard, and the app reaches the
engine only through the module project dependency.

Checks:
  1. source purity in engine-linphone/src/main/kotlin: no app-layer imports
     (org.evensteven.phone.(service|telecom|ui|data|push|messaging|network|
     remote|sms|i18n)), no androidx/compose; android.* imports are by design
     (AudioManager, Handler, ...) and allowed
  2. engine/native absence: no System.load(/loadLibrary native loading, no
     com.tutpro, no baresip tokens org.evensteven.phone.sip.baresip
  3. build shape: com.android.library + kotlin.android, namespace
     org.evensteven.phone.sip, compileSdk 36, minSdk 33; project dependencies
     whitelisted to :sip-api :core-model :core-routing :feature-api plus the
     linphone-sdk-android AAR with firebase/gms excludes; no
     jniLibs.srcDir/externalNativeBuild/ndkBuild/prefab/compose DSL
  4. wiring: settings.gradle.kts includes :engine-linphone behind the
     engineFree guard; app/build.gradle.kts declares
     implementation(project(":engine-linphone")) behind if (!engineFree)
  5. anti-resurrection: class LinphoneEngine is declared in :engine-linphone
     and nowhere under app/src; the ServiceLoader registration lives
     module-side exactly once
  6. module tests stay host-runnable: no org.linphone in
     engine-linphone/src/test (pure helpers without the SDK)

Usage: python3 scripts/check_engine_linphone.py [--root ROOT]
Exit: 0 = PASS, 1 = VIOLATION(s).
"""

import argparse
import re
import sys
from pathlib import Path

MODULE = Path("engine-linphone")
SRC = MODULE / "src/main/kotlin"
TESTS = MODULE / "src/test"
BUILD = MODULE / "build.gradle.kts"
SERVICE_REL = Path("META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider")
MODULE_SERVICE = MODULE / "src/main/resources" / SERVICE_REL
LINPHONE_PROVIDER = "org.evensteven.phone.sip.LinphoneSipEngineFactoryProvider"

# "System.load(" (paren directly after load) must not match System.loadLibrary(.
FORBIDDEN_TOKENS = ("System.load(", "loadLibrary", "com.tutpro",
                    "org.evensteven.phone.sip.baresip")
APP_LAYER_IMPORT = re.compile(
    r"^\s*import\s+org\.evensteven\.phone\.(service|telecom|ui|data|push|messaging|network|remote|sms|i18n)\b",
    re.M,
)
ANDROIDX_IMPORT = re.compile(r"^\s*import\s+androidx\.", re.M)
ANDROIDX_TOKEN = re.compile(r"\bandroidx\.")
COMPOSE_TOKEN = re.compile(r"(?i)compose")
ALLOWED_PROJECTS = {":sip-api", ":core-model", ":core-routing", ":feature-api"}
# Gradle Kotlin DSL accepts both project(":x") and project(path = ":x");
# match by captured path so neither form evades the whitelist/guard checks
# (ccpump #813 defect 1).
PROJECT_DEP = re.compile(r"""project\(\s*(?:path\s*=\s*)?["'](:[^"']+)["']""")
# #831: :app ships the repackaged SDK AAR as a file dependency on the patch
# task output; it is the Linphone SDK's real classpath entry for :app now, so
# it gets the same engineFree-absence guard as the :engine-linphone project
# dependency (an unguarded file dep would put the SDK and its native libs back
# into an engine-free build). Provider wrappers (.get(), .map { ... }) and
# literal linphone .aar paths count too (adversarial round 2).
PATCHED_AAR_DEP = re.compile(
    r"files\s*\([^)]*(?:patchLinphoneAar|linphonePatchedAar|linphone[^)]*\.aar)[^)]*\)",
    re.I,
)
# Every project(...) call must be a literal path the guard scan can resolve:
# project(linphoneModule) would otherwise escape PROJECT_DEP entirely.
PROJECT_CALL = re.compile(r"\bproject\s*\(")
# The guard is only trustworthy while engineFree is the Gradle-property
# binding: a local `val engineFree = false` would always enter the block.
ENGINE_FREE_BINDING = re.compile(
    r'\s*val\s+engineFree\s*=\s*providers\s*\.\s*gradleProperty\s*\(\s*"engineFree"\s*\)\s*\.\s*isPresent\s*'
)
ENGINE_FREE_ASSIGN = re.compile(r"(?m)^[^\n]*\bengineFree\s*=(?!=)[^\n]*$")
# The unpatched SDK coordinate is legitimate only in the non-consumed
# linphoneUpstream holder (input of patchLinphoneAar), never as an app dep.
LINPHONE_COORDINATE = re.compile(r"org\.linphone\s*:\s*linphone-sdk-android")
UPSTREAM_CONFIG_DEP = re.compile(r"linphoneUpstream\s*\([^)]*\)")
# Type-safe project accessors: projects.engineLinphone == project(":engine-linphone").
TYPESAFE_ENGINE = re.compile(r"projects\s*\.\s*engineLinphone\b")
# Modifier-prefixed declarations (internal/open class, annotations) must not
# evade the anti-resurrection scan (ccpump #813 defect 3).
DECL = re.compile(r"(?m)^[^\n]*\bclass\s+LinphoneEngine\b")
ENGINE_FREE_ABSENCE = re.compile(r'!providers\.gradleProperty\("engineFree"\)\.isPresent')

# --- anti-smuggle tokens (audit C): the linphone engine FQCN must never be
# reachable from app sources by reflection or string.
LINPHONE_PROVIDER_TOKEN = "LinphoneSipEngineFactoryProvider"
LINPHONE_ENGINE_CALL_TOKEN = "LinphoneEngine("
# tests read the module sources by path; exact path-string shape allowlisted
ALLOWED_PROVIDER_PATH = (
    "../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/"
    "LinphoneSipEngineFactoryProvider.kt"
)
# app/src/test pins source contracts with contains("LinphoneEngine(") literals
ALLOWED_CONTAINS_CALLS = ('contains("LinphoneEngine(")', "contains('LinphoneEngine(')")
SMUGGLE_SCOPES = ("app/src/main", "app/src/test")


def _comment_spans(text):
    """(start, end) spans of // line and /* */ block comments (nesting aware)."""
    spans = []
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        if ch == '"':
            if text.startswith('"""', i):
                j = text.find('"""', i + 3)
                i = n if j == -1 else j + 3
                continue
            j = i + 1
            while j < n:
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == '"':
                    break
                j += 1
            i = j + 1
            continue
        if ch == "'":
            j = i + 1
            if j < n and text[j] == "\\":
                j += 2
            elif j < n:
                j += 1
            if j < n and text[j] == "'":
                i = j + 1
                continue
        if ch == "/" and i + 1 < n and text[i + 1] == "/":
            j = text.find("\n", i)
            if j == -1:
                j = n
            spans.append((i, j))
            i = j
            continue
        if ch == "/" and i + 1 < n and text[i + 1] == "*":
            depth = 1
            j = i + 2
            while j < n and depth:
                if text[j] == "/" and j + 1 < n and text[j + 1] == "*":
                    depth += 1
                    j += 2
                    continue
                if text[j] == "*" and j + 1 < n and text[j + 1] == "/":
                    depth -= 1
                    j += 2
                    continue
                j += 1
            spans.append((i, min(j, n)))
            i = j
            continue
        i += 1
    return spans


def _strip_comments(text):
    """Comment regions blanked to spaces (line structure preserved)."""
    chars = list(text)
    for start, end in _comment_spans(text):
        for k in range(start, min(end, len(chars))):
            if chars[k] != "\n":
                chars[k] = " "
    return "".join(chars)


def _skip_string_literal(text, i):
    """Index just past the Kotlin string/char literal starting at i (normal,
    raw triple-quoted, or char), so brace counting never sees braces in
    literals (ccpump #813 c2-r2 defect 3)."""
    n = len(text)
    if text[i] == "'":
        j = i + 1
        if j < n and text[j] == "\\":
            j += 2
        elif j < n:
            j += 1
        return j + 1 if j < n and text[j] == "'" else j
    if text.startswith('"""', i):
        j = text.find('"""', i + 3)
        return n if j == -1 else j + 3
    j = i + 1
    while j < n:
        c = text[j]
        if c == "\\":
            j += 2
            continue
        if c == '"':
            return j + 1
        j += 1
    return n


def _if_blocks(text):
    """[(condition, open_brace_index)] for every if (...) { in text."""
    blocks = []
    for m in re.finditer(r"\bif\s*\(", text):
        i = m.end() - 1
        depth = 0
        j = i
        while j < len(text):
            c = text[j]
            if c == "(":
                depth += 1
            elif c == ")":
                depth -= 1
                if depth == 0:
                    break
            j += 1
        cond = text[i + 1:j]
        k = j + 1
        # Opening brace may sit on the next line (Allman style).
        while k < len(text) and text[k].isspace():
            k += 1
        if k < len(text) and text[k] == "{":
            blocks.append((cond, k))
    return blocks


def _inside_guard_block(text, index, cond_pred):
    """True when index sits inside an if (cond_pred) { block, brace-depth aware.

    Reuses the containment shape of _inside_baresip_native_guard in
    check_engine_free.py: every guard opening before index is walked with a
    brace counter, so a statement placed just after the closing brace is NOT
    contained even when the guard text is still within look-back reach.
    """
    for cond, open_b in _if_blocks(text):
        if open_b >= index:
            continue
        if not cond_pred(cond):
            continue
        depth = 1
        closed = False
        k = open_b + 1
        while k < index:
            ch = text[k]
            if ch in "\"'":
                k = _skip_string_literal(text, k)
                continue
            if ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    closed = True
                    break
            k += 1
        if not closed and depth >= 1:
            return True
    # single-line if (cond) stmt; without braces the statement runs to ';'
    for m in re.finditer(r"\bif\s*\(", text):
        i = m.end() - 1
        depth = 0
        j = i
        while j < len(text):
            c = text[j]
            if c == "(":
                depth += 1
            elif c == ")":
                depth -= 1
                if depth == 0:
                    break
            j += 1
        cond = text[i + 1:j]
        k = j + 1
        while k < len(text) and text[k].isspace():
            k += 1
        if k < len(text) and text[k] == "{":
            continue
        if not cond_pred(cond):
            continue
        if m.start() >= index:
            continue
        # Brace-less if guards only its own logical line (paren-aware, so
        # wrapped calls continue; a later unguarded statement is NOT
        # contained) — ccpump #813 defect 2.
        depth_paren = 0
        end = k
        while end < len(text):
            ch = text[end]
            if ch == "(":
                depth_paren += 1
            elif ch == ")":
                depth_paren -= 1
            elif ch in "\n;" and depth_paren <= 0:
                break
            end += 1
        if k <= index < end and "{" not in text[k:index]:
            return True
    return False


_ABSENCE_FORMS = (
    re.compile(r"\s*!\s*engineFree\s*"),
    re.compile(r'\s*!\s*providers\s*\.\s*gradleProperty\s*\(\s*"engineFree"\s*\)\s*\.\s*isPresent\s*'),
)


def _absence_cond(cond):
    # Whole-condition match only: `!engineFree || true` must NOT pass as a
    # guard (ccpump #813 defect 2).
    return any(p.fullmatch(cond) for p in _ABSENCE_FORMS)


def _inside_absence_guard(text, index):
    """True when index sits inside an engineFree-ABSENCE if-block."""
    return _inside_guard_block(text, index, _absence_cond)


def _blank_allowlisted(line):
    """Blank allowlisted legit test shapes (exact path strings, contains pins)."""
    chars = list(line)
    spans = []
    start = 0
    while True:
        i = line.find(ALLOWED_PROVIDER_PATH, start)
        if i < 0:
            break
        spans.append((i, i + len(ALLOWED_PROVIDER_PATH)))
        start = i + len(ALLOWED_PROVIDER_PATH)
    for wrapper in ALLOWED_CONTAINS_CALLS:
        start = 0
        while True:
            i = line.find(wrapper, start)
            if i < 0:
                break
            spans.append((i, i + len(wrapper)))
            start = i + len(wrapper)
    for s, e in spans:
        for k in range(s, min(e, len(chars))):
            chars[k] = " "
    return "".join(chars)


def _smuggle_lines(root, rel_dir):
    """Violation lines: app sources referencing the linphone engine FQCN.

    Tokens: LinphoneSipEngineFactoryProvider, LinphoneEngine( and
    Class.forName(...org.evensteven...) reflection. Legit test shapes
    (exact source-path strings, contains("LinphoneEngine(") contract pins)
    are allowlisted by exact-span blanking before scanning.
    """
    out = []
    base = Path(root) / rel_dir
    if not base.is_dir():
        return out
    for path in sorted(base.rglob("*")):
        if not path.is_file() or path.suffix not in (".kt", ".java"):
            continue
        rel = path.relative_to(root)
        text = path.read_text(encoding="utf-8", errors="replace")
        for n, line in enumerate(text.splitlines(), 1):
            scan = _blank_allowlisted(line) if rel_dir.endswith("app/src/test") else line
            toks = []
            if LINPHONE_PROVIDER_TOKEN in scan:
                toks.append(LINPHONE_PROVIDER_TOKEN)
            if LINPHONE_ENGINE_CALL_TOKEN in scan:
                toks.append(LINPHONE_ENGINE_CALL_TOKEN)
            if "Class.forName" in scan and "org.evensteven" in scan:
                toks.append("Class.forName(org.evensteven)")
            for tok in toks:
                out.append(f"{rel}:{n}: linphone engine smuggle {tok}")
    return out


def source_files(root):
    # Scan all of src/main (kotlin/ and java/ roots alike — a .java leak
    # under src/main/java must not evade the purity scan, ccpump #813 c2-r1).
    base = Path(root) / MODULE / "src/main"
    return sorted(base.rglob("*.kt")) + sorted(base.rglob("*.java"))


def _code_spans(text):
    """Comment + string literal spans; build-shape needles must occur
    outside them (ccpump #813 c2-r1 defect 1)."""
    spans = list(_comment_spans(text))
    ordered = sorted(spans)
    ci = 0
    n = len(text)
    i = 0
    while i < n:
        while ci < len(ordered) and ordered[ci][1] <= i:
            ci += 1
        if ci < len(ordered) and ordered[ci][0] <= i < ordered[ci][1]:
            i = ordered[ci][1]
            continue
        if text[i] in "\"'":
            j = _skip_string_literal(text, i)
            spans.append((i, j))
            i = j
            continue
        i += 1
    return spans


def _found_outside(text, needle, spans):
    start = 0
    while True:
        i = text.find(needle, start)
        if i == -1:
            return False
        if not any(s <= i < e for s, e in spans):
            return True
        start = i + 1


def problems(root):
    """Return a list of engine-linphone boundary violations for the tree."""
    root = Path(root)
    out = []

    files = source_files(root)
    if not files:
        out.append(f"missing sources under {SRC}")
    texts = []
    for path in files:
        rel = path.relative_to(root)
        text = path.read_text(encoding="utf-8", errors="replace")
        texts.append(text)
        for n, line in enumerate(text.splitlines(), 1):
            if ANDROIDX_IMPORT.match(line):
                out.append(f"{rel}:{n}: AndroidX import")
            if APP_LAYER_IMPORT.match(line):
                out.append(f"{rel}:{n}: app-layer import {line.strip()!r}")
        if ANDROIDX_TOKEN.search(_strip_comments(text)):
            out.append(f"{rel}: androidx reference")
        for n, line in enumerate(_strip_comments(text).splitlines(), 1):
            if COMPOSE_TOKEN.search(line):
                out.append(f"{rel}:{n}: compose reference")
        for token in FORBIDDEN_TOKENS:
            if token in text:
                out.append(f"{rel}: engine/native reference {token!r}")

    tests_dir = root / TESTS
    if tests_dir.is_dir():
        for path in sorted(tests_dir.rglob("*")):
            if not path.is_file() or path.suffix not in (".kt", ".java"):
                continue
            rel = path.relative_to(root)
            text = path.read_text(encoding="utf-8", errors="replace")
            if "org.linphone" in text:
                out.append(f"{rel}: module test references org.linphone (host-runnable tests must stay SDK-free)")

    build_path = root / BUILD
    if not build_path.is_file():
        out.append(f"missing {BUILD}")
    else:
        build = build_path.read_text(encoding="utf-8", errors="replace")
        # Build-shape checks run on comment-stripped code so a commented
        # mention cannot satisfy/spoof them (ccpump #813 c2-r2 defect 1).
        build_code = _strip_comments(build)
        spans = _code_spans(build)
        if not _found_outside(build, "android.library", spans):
            out.append("engine-linphone build missing com.android.library")
        if not _found_outside(build, "kotlin.android", spans):
            out.append("engine-linphone build missing kotlin.android")
        if not _found_outside(build, 'namespace = "org.evensteven.phone.sip"', spans):
            out.append("engine-linphone build namespace is not org.evensteven.phone.sip")
        if not _found_outside(build, "compileSdk = 36", spans):
            out.append("engine-linphone build compileSdk is not 36")
        if not _found_outside(build, "minSdk = 33", spans):
            out.append("engine-linphone build minSdk is not 33")
        # Absence checks stay fail-closed on comment-stripped code (string
        # mentions count): a real .aar/compose declaration lives in strings.
        if "android.application" in build_code:
            out.append("engine-linphone build declares com.android.application (must be android-library)")
        for bad in ("compose", ".aar"):
            if bad in build_code:
                out.append(f"engine-linphone build contains forbidden {bad!r}")
        for dsl in ("jniLibs.srcDir", "externalNativeBuild", "ndkBuild", "prefab"):
            if dsl in build_code:
                out.append(f"engine-linphone build declares native DSL {dsl!r}")
        # Commented-out declarations must not satisfy the checks below:
        # match against comment-stripped code (ccpump #813 c2 defects 1,3).
        for m in PROJECT_DEP.finditer(build_code):
            if m.group(1) not in ALLOWED_PROJECTS:
                out.append(
                    f'engine-linphone build project dependency not whitelisted: project("{m.group(1)}")'
                )
        if not _found_outside(build, "libs.linphone.sdk", spans):
            out.append("engine-linphone build no longer declares libs.linphone.sdk")
        else:
            for exclude in ('exclude(group = "com.google.firebase")',
                             'exclude(group = "com.google.android.gms")'):
                if not _found_outside(build, exclude, spans):
                    out.append(
                        f"engine-linphone build linphone.sdk AAR missing {exclude}"
                    )

    settings = root / "settings.gradle.kts"
    if not settings.is_file():
        out.append("missing settings.gradle.kts")
    else:
        settings_text = settings.read_text(encoding="utf-8", errors="replace")
        settings_code = _strip_comments(settings_text)
        # Whitespace variants (include (":engine-linphone")) are legal Kotlin
        # and must be seen by the guard-containment check (ccpump #813 c2).
        indexes = [m.start() for m in re.finditer(
            r'include\s*\(\s*":engine-linphone"\s*\)', settings_code)]
        if not indexes:
            out.append("settings.gradle.kts does not include :engine-linphone at all")
        for index in indexes:
            if not _inside_absence_guard(settings_code, index):
                out.append("settings.gradle.kts includes :engine-linphone without the engineFree guard")
    app_build_p = root / "app/build.gradle.kts"
    if not app_build_p.is_file():
        out.append("missing app/build.gradle.kts")
    else:
        app_build = app_build_p.read_text(encoding="utf-8", errors="replace")
        app_code = _strip_comments(app_build)
        indexes = [m.start() for m in PROJECT_DEP.finditer(app_code)
                   if m.group(1) == ":engine-linphone"]
        if not indexes:
            out.append('app/build.gradle.kts no longer declares project(":engine-linphone")')
        for index in indexes:
            if not _inside_absence_guard(app_code, index):
                out.append("app/build.gradle.kts :engine-linphone dependency is not guarded by if (!engineFree)")
        # #831: the patched AAR file dependency is the SDK's real classpath
        # entry for :app; it must stay inside the same guard. Presence is
        # required too, so a silent revert to the unpatched SDK wiring fails.
        aar_indexes = [m.start() for m in PATCHED_AAR_DEP.finditer(app_code)]
        if not aar_indexes:
            out.append(
                "app/build.gradle.kts no longer ships the patched Linphone AAR "
                "(files(patchLinphoneAar))"
            )
        for index in aar_indexes:
            if not _inside_absence_guard(app_code, index):
                out.append(
                    "app/build.gradle.kts patched Linphone AAR dependency is not "
                    "guarded by if (!engineFree)"
                )
        # A project(...) argument the literal scan cannot resolve (a variable
        # holding ":engine-linphone") would escape the guard check entirely.
        for m in PROJECT_CALL.finditer(app_code):
            if not PROJECT_DEP.match(app_code, m.start()):
                out.append(
                    "app/build.gradle.kts has a project(...) dependency the checker "
                    "cannot resolve to a literal path"
                )
        # The unpatched SDK coordinate may live only in the non-consumed
        # linphoneUpstream holder (patchLinphoneAar's input), never as a
        # dependency of the app itself outside the guard.
        coordinate_text = list(app_code)
        for m in UPSTREAM_CONFIG_DEP.finditer(app_code):
            for k in range(*m.span()):
                coordinate_text[k] = " "
        coordinate_text = "".join(coordinate_text)
        for m in LINPHONE_COORDINATE.finditer(coordinate_text):
            if not _inside_absence_guard(app_code, m.start()):
                out.append(
                    "app/build.gradle.kts carries the Linphone SDK coordinate "
                    "outside the engineFree guard"
                )
        for m in TYPESAFE_ENGINE.finditer(app_code):
            if not _inside_absence_guard(app_code, m.start()):
                out.append(
                    "app/build.gradle.kts projects.engineLinphone dependency is "
                    "not guarded by if (!engineFree)"
                )
        # The guard itself is only trustworthy while engineFree is the
        # Gradle-property binding; a local `val engineFree = false` would make
        # every if (!engineFree) block always enter.
        assignments = ENGINE_FREE_ASSIGN.findall(app_code)
        if len(assignments) != 1 or not ENGINE_FREE_BINDING.fullmatch(assignments[0]):
            out.append(
                "app/build.gradle.kts engineFree is not the trusted "
                'providers.gradleProperty("engineFree").isPresent binding'
            )

    core_text = "\n".join(texts)
    if not DECL.search(_strip_comments(core_text)):
        out.append("engine-linphone no longer declares class LinphoneEngine")
    app_src = root / "app/src"
    if app_src.is_dir():
        for path in sorted(app_src.rglob("*.kt")) + sorted(app_src.rglob("*.java")):
            text = path.read_text(encoding="utf-8", errors="replace")
            if DECL.search(_strip_comments(text)):
                out.append(f"moved type still declared in app: LinphoneEngine ({path.relative_to(root)})")
    for scope in SMUGGLE_SCOPES:
        for v in _smuggle_lines(root, scope):
            out.append(v)

    service_path = root / MODULE_SERVICE
    if not service_path.is_file():
        out.append(f"missing {MODULE_SERVICE}")
    else:
        entries = [
            line.strip()
            for line in service_path.read_text(encoding="utf-8", errors="replace").splitlines()
            if line.strip() and not line.strip().startswith("#")
        ]
        if entries != [LINPHONE_PROVIDER]:
            out.append(
                f"{MODULE_SERVICE} must register exactly {LINPHONE_PROVIDER} once, "
                f"found {entries}"
            )

    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--root", default=".", help="repository root")
    args = ap.parse_args(argv)
    found = problems(Path(args.root))
    for p in found:
        print("VIOLATION " + p)
    print(f"engine-linphone-boundary: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
