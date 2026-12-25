#!/usr/bin/env python3
"""Boundary check for the engine-free build variant (issue #25).

`-PengineFree` must produce an app with NO SIP engine while the default
build stays behavior-identical. This checker is the lexical guard for that
claim; it does not run Gradle.

Checks:
  1. settings.gradle.kts includes :engine-baresip only behind the
     engineFree presence guard.
  2. app/build.gradle.kts publishes BuildConfig ENGINE_FREE, makes the
     :engine-baresip and :engine-linphone dependencies conditional, adds the
     engineFull source root only for engine builds, and registers the
     engineFree manifest overlay; the Linphone SDK moved module-side and now
     lives in engine-linphone/build.gradle.kts behind the engineFree-absence
     guard (the app no longer declares it).
  3. no org.linphone import (and no :engine-baresip app-layer import)
     remains under app/src/main: adapters live in app/src/engineFull or
     :engine-linphone.
  4. the provider registration exists exactly where ServiceLoader reads it:
     the baresip provider app-side in
     app/src/engineFull/resources/META-INF/services/... exactly once (and
     never the linphone provider), the linphone provider module-side in
     engine-linphone/src/main/resources/META-INF/services/... exactly once;
     :engine-baresip stays a pure adapter module and cannot construct the
     app-side Android port, so the app-side provider implementation lives in
     engineFull and the engine itself in :engine-linphone.
  5. the engineFree manifest overlay disables the VoIP ConnectionService,
     and the R8 keep rule for discovered providers is present.

Usage: python3 scripts/check_engine_free.py [--root ROOT]
Exit: 0 = PASS, 1 = VIOLATION(s).
"""

import argparse
import re
import sys
from pathlib import Path

SETTINGS = Path("settings.gradle.kts")
APP_BUILD = Path("app/build.gradle.kts")
APP_MAIN = Path("app/src/main")
ENGINE_FULL = Path("app/src/engineFull")
MODULE_BUILD = Path("engine-linphone/build.gradle.kts")
MODULE_SRC = Path("engine-linphone/src/main/kotlin")
MODULE_ENGINE = MODULE_SRC / "org/evensteven/phone/sip/LinphoneEngine.kt"
SERVICE_REL = Path("META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider")
APP_SERVICE = ENGINE_FULL / "resources" / SERVICE_REL
MODULE_SERVICE = Path("engine-linphone/src/main/resources") / SERVICE_REL
SIPAPI_TEST_SERVICE = Path("sip-api/src/test/resources") / SERVICE_REL
LINPHONE_PROVIDER = "org.evensteven.phone.sip.LinphoneSipEngineFactoryProvider"
BARESIP_PROVIDER = "org.evensteven.phone.sip.baresip.BaresipSipEngineFactoryProvider"
ENGINE_FREE_MANIFEST = Path("app/src/engineFree/AndroidManifest.xml")
PROGUARD = Path("app/proguard-rules.pro")

# --- anti-smuggle tokens (audit C): linphone engine FQCN reachable from app
LINPHONE_PROVIDER_TOKEN = "LinphoneSipEngineFactoryProvider"
LINPHONE_ENGINE_CALL_TOKEN = "LinphoneEngine("
ALLOWED_PROVIDER_PATH = (
    "../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/"
    "LinphoneSipEngineFactoryProvider.kt"
)
ALLOWED_CONTAINS_CALLS = ('contains("LinphoneEngine(")', "contains('LinphoneEngine(')")
SMUGGLE_SCOPES = ("app/src/main", "app/src/test")

LANGUAGE_IMPORT = re.compile(r"(?m)^\s*import\s+org\.linphone\.")
BARESIP_IMPORT = re.compile(r"(?m)^\s*import\s+org\.evensteven\.phone\.sip\.baresip\.")
# #834: ML Kit is a Google artifact; it may only be imported from the
# opt-in mlkitFull source tree, never from app/src/main or the stub.
MLKIT_IMPORT = re.compile(r"(?m)^\s*import\s+com\.google\.mlkit\.")
# #834 K11: the Moonshine AAR may only be imported from the opt-in moonshineFull
# source tree, never from app/src/main, the stub or a shared test tree.
MOONSHINE_IMPORT = re.compile(r"(?m)^\s*import\s+ai\.moonshine\.")
SYSTEM_LOAD_CALL = "System.load("
ENGINE_KIND_TOKENS = (
    "SipEngineKind.BARESIP",
    "SipEngineKind.LINPHONE",
    '"BARESIP"',
    '"LINPHONE"',
)
# Allowlist (issue #21 acceptance B, shape G): the settings screen enumerates
# the radio rows straight off the engine-kind enum (testTag at :438), so its
# SipEngineKind.LINPHONE branch is pre-existing UI, not an engine-kind
# behavior branch above the port; the guard skips this one file.
G_ALLOWLIST = Path("app/src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt")
REVERSE_LAYER_IMPORT = re.compile(
    r"(?m)^[ \t]*import\s+org\.evensteven\.phone\.(service|telecom|ui|data|push|messaging|network|remote|sms|i18n)\b",
)


def _text(root, rel):
    path = Path(root) / rel
    if not path.is_file():
        return None
    return path.read_text(encoding="utf-8", errors="replace")


ENGINE_FREE_ABSENCE = re.compile(r'!providers\.gradleProperty\("engineFree"\)\.isPresent')

# Parity with check_engine_linphone.py: Gradle Kotlin DSL accepts both
# project(":x") and project(path = ":x"); match by captured path so neither
# form evades the guard checks, and flag project(...) calls the literal scan
# cannot resolve (a variable holding ":engine-baresip" would escape entirely).
# The closing quote must be followed by the call's closing paren: a concat-headed
# project(":engine-" + "baresip") then falls through to the unresolvable flag
# instead of prefix-matching. project and ( may be spaced (FP guard parity).
PROJECT_DEP = re.compile(r"""project\s*\(\s*(?:path\s*=\s*)?["'](:[^"']+)["']\s*\)""")
PROJECT_CALL = re.compile(r"\bproject\s*\(")
# Type-safe project accessors (projects.engineBaresip, also backticked
# projects.`engineBaresip`) spell the same module dependency; unguarded they
# ship the engine module into an engine-free build.
TYPESAFE_BARESIP = re.compile(r"projects\s*\.\s*`?engineBaresip`?(?!\w)")
TYPESAFE_LINPHONE = re.compile(r"projects\s*\.\s*`?engineLinphone`?(?!\w)")
# The unpatched Linphone SDK coordinate is legitimate only in the non-consumed
# linphoneUpstream holder (patchLinphoneAar's input), never as an app dep.
# Concat spellings ("org.linphone:" + "linphone-sdk-android:5.3.9") are caught
# by the chain joiner below; the exclude(group = "org.linphone", module = ...)
# form has no colon after org.linphone and must never match.
LINPHONE_COORDINATE = re.compile(r"org\.linphone\s*:\s*linphone-sdk-android")


def _comment_spans(text):
    """(start, end) spans of // line and /* */ block comments (nesting aware)."""
    spans = []
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        if ch == '"':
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
    literals (parity with check_engine_linphone.py)."""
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
        while k < len(text) and text[k].isspace():
            k += 1
        if k < len(text) and text[k] == "{":
            blocks.append((cond, k))
    return blocks


def _holder_spans(text):
    """[(start, end)] of linphoneUpstream(...) calls, paren-nesting aware with
    string literals skipped, so nested parens (files("a.jar"), ...) stay inside
    the holder span instead of truncating it at the first ')'."""
    spans = []
    for m in re.finditer(r"linphoneUpstream\s*\(", text):
        open_i = m.end() - 1
        depth = 0
        k = open_i
        n = len(text)
        closed = False
        while k < n:
            ch = text[k]
            if ch in "\"'":
                k = _skip_string_literal(text, k)
                continue
            if ch == "(":
                depth += 1
            elif ch == ")":
                depth -= 1
                if depth == 0:
                    spans.append((m.start(), k + 1))
                    closed = True
                    break
            k += 1
        if not closed:
            spans.append((m.start(), n))
    return spans


_STRING_LIT = re.compile(r'"((?:[^"\\\n]|\\.)*)"')


def _concat_chains(text):
    """[(start, end, joined)] maximal "a" + "b" literal chains: consecutive
    double-quoted literals joined by '+' only (whitespace allowed around the
    plus). Values concatenate in order, so split spellings of one path join
    back into it; variable-held fragments break the chain and stay out of
    scope (lexical checker)."""
    lits = [
        (m.start(), m.end(), m.group(1))
        for m in _STRING_LIT.finditer(text)
        # skip triple-quote artifacts: a literal touching another quote on
        # either side is part of a """ raw string, not a concat operand
        if not (
            (m.start() > 0 and text[m.start() - 1] == '"')
            or (m.end() < len(text) and text[m.end()] == '"')
        )
    ]
    chains = []
    i = 0
    n = len(lits)
    while i < n:
        j = i
        while j + 1 < n:
            gap = text[lits[j][1]:lits[j + 1][0]]
            if re.fullmatch(r"\s*\+\s*", gap) is None:
                break
            j += 1
        if j > i:
            joined = "".join(lit[2] for lit in lits[i:j + 1])
            chains.append((lits[i][0], lits[j][1], joined))
            i = j + 1
        else:
            i += 1
    return chains


def _needle_anywhere(raw, code, needle):
    """True when needle occurs in the raw text or inside any concat chain value
    (split spellings still satisfy presence; comment mentions in raw keep the
    old raw behaviour)."""
    if needle in raw:
        return True
    return any(needle in joined for _s, _e, joined in _concat_chains(code))


def _inside_guard_block(text, index, cond_pred):
    """True when index sits inside an if (cond_pred) { block, brace-depth aware."""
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
        while k < len(text) and text[k] in " \t":
            k += 1
        if k < len(text) and text[k] == "{":
            continue
        if not cond_pred(cond):
            continue
        if m.start() >= index:
            continue
        # Brace-less if guards only its own logical line (paren-aware).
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
    # Whole-condition match (parity with check_engine_linphone.py):
    # `!engineFree || true` and the bare presence form must not pass.
    return any(p.fullmatch(cond) for p in _ABSENCE_FORMS)


def _inside_absence_guard(text, index):
    """True when index sits inside an engineFree-ABSENCE if-block."""
    return _inside_guard_block(text, index, _absence_cond)


def _inside_enginefree_guard(text, index):
    """True when index sits inside an if-block whose condition mentions engineFree."""
    return _inside_guard_block(text, index, lambda c: "engineFree" in c)


def _inside_if_guard(text, index, token, negated=False):
    """True when index sits inside an `if (.. token ..)` block whose condition
    uses [token] with the required polarity.

    K11: matching the token regardless of polarity let a flipped condition
    (`if (engineFree && ...)` instead of `if (!engineFree && ...)`) pass.
    Built on the shared brace walker so the braceless-if handling cannot drift.
    """
    def polarity_ok(cond):
        if not re.search(r"\b" + re.escape(token) + r"\b", cond):
            return False
        is_negated = re.search(r"!\s*" + re.escape(token) + r"\b", cond) is not None
        return is_negated == negated

    return _inside_guard_block(text, index, polarity_ok)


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
    """Violation lines: app sources referencing the linphone engine FQCN."""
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


def _inside_baresip_native_guard(text, index):
    """True when index sits inside an `if (.. baresipNative ..) {` block."""
    guard = re.compile(r"if\s*\([^)]*\bbaresipNative\b[^)]*\)\s*\{")
    saw_guard = False
    for m in guard.finditer(text):
        if m.start() >= index:
            continue
        saw_guard = True
        depth = 1
        closed = False
        for ch in text[m.end():index]:
            if ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    closed = True
                    break
        if not closed and depth >= 1:
            return True
    single = re.compile(r"if\s*\([^)]*\bbaresipNative\b[^)]*\)\s*(?!\{)")
    for m in single.finditer(text):
        if m.start() >= index:
            continue
        semi = text.find(";", m.end())
        if semi == -1 or index < semi:
            if "{" not in text[m.end():index]:
                return True
    if saw_guard:
        return False
    window_start = max(0, index - 400)
    j = text.rfind("baresipNative", window_start, index)
    if j >= 0:
        seg = text[j:index]
        net = seg.count("{") - seg.count("}")
        if net > 0:
            return True
    return False



def _token_lines(text, token, import_re):
    """Line numbers (1-based) whose text contains token, skipping import lines
    and comment-only lines (a KDoc mention is not a code reference)."""
    hits = []
    for n, line in enumerate(text.splitlines(), 1):
        stripped = line.lstrip()
        if stripped.startswith(("*", "//", "/*")):
            continue
        if token in line and not import_re.match(line):
            hits.append(n)
    return hits


def problems(root):
    """Return a list of engine-free boundary violations for the tree at root."""
    root = Path(root)
    out = []

    settings = _text(root, SETTINGS)
    if settings is None:
        out.append(f"missing {SETTINGS}")
    else:
        settings_code = _strip_comments(settings)
        indexes = [m.start() for m in re.finditer(
            r'include\s*\(\s*(?:path\s*=\s*)?["\']:engine-baresip["\']\s*\)', settings_code)]
        if not indexes:
            out.append("settings.gradle.kts does not include :engine-baresip at all")
        for index in indexes:
            if not _inside_absence_guard(settings_code, index):
                out.append("settings.gradle.kts includes :engine-baresip without the engineFree guard")
        if 'gradleProperty("engineFree")' not in settings:
            out.append("settings.gradle.kts has no engineFree property guard")

    app_build = _text(root, APP_BUILD)
    if app_build is None:
        out.append(f"missing {APP_BUILD}")
    else:
        if 'gradleProperty("engineFree")' not in app_build:
            out.append("app/build.gradle.kts does not read the engineFree property")
        if 'buildConfigField("boolean", "ENGINE_FREE", engineFree.toString())' not in app_build:
            out.append("app/build.gradle.kts does not publish BuildConfig ENGINE_FREE")
        if "if (!engineFree)" not in app_build:
            out.append("app/build.gradle.kts has no if (!engineFree) conditional")
        if "libs.linphone.sdk" in app_build:
            out.append(
                "app/build.gradle.kts must not declare libs.linphone.sdk "
                "(module-side :engine-linphone owns it)"
            )
        app_code = _strip_comments(app_build)
        # #25 mutation: a direct Maven linphone coordinate dependency evaded the
        # catalog-alias check above. The unpatched SDK coordinate may live only
        # in the non-consumed linphoneUpstream holder (patchLinphoneAar's
        # input); every other occurrence must sit inside the engineFree-absence
        # guard (parity check_engine_linphone.py). Holder spans are paren
        # nesting aware (nested args stay inside) and concat spellings are
        # caught through their joined chain value.
        holder_spans = _holder_spans(app_code)
        coordinate_text = list(app_code)
        for s, e in holder_spans:
            for k in range(s, min(e, len(coordinate_text))):
                coordinate_text[k] = " "
        coordinate_text = "".join(coordinate_text)
        coordinate_hits = [m.start() for m in LINPHONE_COORDINATE.finditer(coordinate_text)]
        for start, end, joined in _concat_chains(app_code):
            if any(s <= start < e for s, e in holder_spans):
                continue
            if any(start <= h < end for h in coordinate_hits):
                continue  # a literal inside the chain already matched directly
            if "org.linphone:linphone-sdk-android" in joined:
                coordinate_hits.append(start)
        coordinate_hits = list(dict.fromkeys(coordinate_hits))
        for index in coordinate_hits:
            if not _inside_absence_guard(app_code, index):
                out.append(
                    "app/build.gradle.kts carries the Linphone SDK coordinate "
                    "outside the engineFree guard"
                )
        linphone_indexes = [m.start() for m in PROJECT_DEP.finditer(app_code)
                            if m.group(1) == ":engine-linphone"]
        if not linphone_indexes and not any(TYPESAFE_LINPHONE.finditer(app_code)):
            out.append('app/build.gradle.kts no longer declares project(":engine-linphone")')
        for index in linphone_indexes:
            if not _inside_absence_guard(app_code, index):
                out.append(":engine-linphone dependency is not guarded by if (!engineFree)")
        baresip_indexes = [m.start() for m in PROJECT_DEP.finditer(app_code)
                           if m.group(1) == ":engine-baresip"]
        if not baresip_indexes and not any(TYPESAFE_BARESIP.finditer(app_code)):
            out.append('app/build.gradle.kts no longer declares project(":engine-baresip")')
        for index in baresip_indexes:
            if not _inside_absence_guard(app_code, index):
                out.append(":engine-baresip dependency is not guarded by if (!engineFree)")
        # #25 mutation: project(path = ":engine-baresip") and a variable-held
        # path must not escape the literal scan (parity check_engine_linphone).
        for m in PROJECT_CALL.finditer(app_code):
            if not PROJECT_DEP.match(app_code, m.start()):
                out.append(
                    "app/build.gradle.kts has a project(...) dependency the checker "
                    "cannot resolve to a literal path"
                )
        for pattern, module in ((TYPESAFE_BARESIP, ":engine-baresip"),
                                (TYPESAFE_LINPHONE, ":engine-linphone")):
            for m in pattern.finditer(app_code):
                if not _inside_absence_guard(app_code, m.start()):
                    out.append(
                        f"{module} dependency is not guarded by if (!engineFree) "
                        f"(projects accessor)"
                    )
        if not _needle_anywhere(app_build, app_code, "src/engineFull/java"):
            out.append("app/build.gradle.kts does not add src/engineFull/java")
        else:
            src_indexes = [m.start() for m in re.finditer(re.escape("src/engineFull/java"), app_code)]
            for start, end, joined in _concat_chains(app_code):
                if "src/engineFull/java" in joined and not any(
                    start <= h < end for h in src_indexes
                ):
                    src_indexes.append(start)
            for index in src_indexes:
                if not _inside_absence_guard(app_code, index):
                    out.append("src/engineFull/java is not guarded by if (!engineFree)")
        # #25 mutation: the engineFull resources source set, the engineFullTest
        # source set and the engineFree manifest overlay registration each
        # passed unguarded; split spellings join through their concat chain and
        # are guard-checked at the chain start (guarded splits stay green).
        for needle in ("src/engineFull/resources", "src/engineFullTest/java"):
            indexes = [m.start() for m in re.finditer(re.escape(needle), app_code)]
            for start, end, joined in _concat_chains(app_code):
                if needle in joined and not any(start <= h < end for h in indexes):
                    indexes.append(start)
            indexes = list(dict.fromkeys(indexes))
            for index in indexes:
                if not _inside_absence_guard(app_code, index):
                    out.append(f"{needle} is not guarded by if (!engineFree)")
        overlay_indexes = [
            m.start() for m in re.finditer(re.escape("src/engineFree/AndroidManifest.xml"), app_code)
        ]
        for start, end, joined in _concat_chains(app_code):
            if "src/engineFree/AndroidManifest.xml" in joined and not any(
                start <= h < end for h in overlay_indexes
            ):
                overlay_indexes.append(start)
        overlay_indexes = list(dict.fromkeys(overlay_indexes))
        for index in overlay_indexes:
            if not _inside_if_guard(app_code, index, "engineFree", negated=False):
                out.append(
                    "src/engineFree/AndroidManifest.xml overlay is not registered "
                    "inside the if (engineFree) guard"
                )
        if not _needle_anywhere(app_build, app_code, "src/engineFree/AndroidManifest.xml"):
            out.append("app/build.gradle.kts does not register the engineFree manifest overlay")
        if "merges +=" not in app_build or str(SERVICE_REL) not in app_build:
            out.append("app/build.gradle.kts does not merge the provider service files")
        for m in re.finditer(r"jniLibs\.srcDir\(", app_code):
            # #834: the NPU captions build stages its four pinned libraries from
            # generated/nemotronNpuJni behind if (nemotronNpu) - the same
            # opt-in shape as the baresip payload, never in a base build.
            if not (_inside_baresip_native_guard(app_code, m.start())
                    or _inside_if_guard(app_code, m.start(), "nemotronNpu", negated=False)):
                line_no = app_code.count("\n", 0, m.start()) + 1
                out.append(
                    f"app/build.gradle.kts:{line_no}: "
                    "jniLibs.srcDir outside the baresipNative/nemotronNpu guard"
                )
        # #834: the app's only native CMake module (codec guard, PCM tap) must
        # never be configured for an engine-free build.
        for m in re.finditer(r"src/main/cpp/CMakeLists\.txt", app_build):
            if not _inside_if_guard(app_build, m.start(), "engineFree", negated=True):
                out.append(
                    "app/build.gradle.kts: native CMake path is not guarded by !engineFree"
                )
        build_lines = app_build.splitlines()
        for n, line in enumerate(build_lines, 1):
            if "pickFirst" in line:
                window = "\n".join(build_lines[n - 1 : n + 8])
                if "libbaresip" in window:
                    out.append(
                        f"app/build.gradle.kts:{n}: packaging pickFirst mentions libbaresip"
                    )
        # #834 ML Kit gating: the Google artifact only behind -PmlkitEngine,
        # exactly one of the full/stub catalogs on the source path, and an
        # engineFree combination rejected.
        # Every declaration, not just the first: a second unguarded line must
        # fail (mutation-resistant, K11).
        mlkit_indexes = [
            m.start()
            for m in re.finditer(re.escape("libs.mlkit.genai.speech.recognition"), app_build)
        ]
        if not mlkit_indexes:
            out.append("app/build.gradle.kts no longer declares libs.mlkit.genai.speech.recognition")
        for idx in mlkit_indexes:
            window = app_build[max(0, idx - 800):idx]
            if "if (mlkitEngine)" not in window:
                out.append("libs.mlkit.genai.speech.recognition is not guarded by if (mlkitEngine)")
        for needle, guard in (
            ('"src/mlkitFull/java"', "if (mlkitEngine)"),
            ('"src/mlkitStub/java"', "else"),
        ):
            idx = app_build.find(needle)
            if idx < 0:
                out.append(f"app/build.gradle.kts does not add {needle}")
            else:
                window = app_build[max(0, idx - 300):idx]
                if guard not in window:
                    out.append(f"{needle} is not behind the {guard} source-set split")
        if "mlkitEngine && engineFree" not in app_build:
            out.append("app/build.gradle.kts does not reject -PmlkitEngine with -PengineFree")
        if "mlkitEngine && fdroidWithoutAmr" not in app_build:
            out.append("app/build.gradle.kts does not reject -PmlkitEngine with -PfdroidWithoutAmr")
        if re.search(r"compileOnly\s*\(\s*libs\.mlkit", app_build):
            out.append("app/build.gradle.kts smuggles ML Kit through compileOnly")
        # #834 K11: same confinement for Moonshine (the review showed no guard
        # script mentioned it, so moving the AAR out of its guard stayed green).
        moonshine_indexes = [
            m.start()
            for m in re.finditer(re.escape("ai.moonshine:moonshine-voice"), app_build)
        ]
        if not moonshine_indexes:
            out.append("app/build.gradle.kts no longer declares the Moonshine AAR")
        for idx in moonshine_indexes:
            window = app_build[max(0, idx - 800):idx]
            if "if (moonshineEngine)" not in window:
                out.append("ai.moonshine:moonshine-voice is not guarded by if (moonshineEngine)")
        for needle, guard in (
            ('"src/moonshineFull/java"', "if (moonshineEngine)"),
            ('"src/moonshineStub/java"', "else"),
        ):
            idx = app_build.find(needle)
            if idx < 0:
                out.append(f"app/build.gradle.kts does not add {needle}")
            else:
                window = app_build[max(0, idx - 300):idx]
                if guard not in window:
                    out.append(f"{needle} is not behind the {guard} source-set split")
        # Exact positive condition text + a throw in the body: a flipped
        # `!moonshineEngine && engineFree` must not satisfy the pin (K11/K23).
        for pattern, label in (
            (
                r"if\s*\(\s*moonshineEngine\s*&&\s*engineFree\s*\)",
                "-PmoonshineEngine with -PengineFree",
            ),
            (
                r"if\s*\(\s*moonshineEngine\s*&&\s*fdroidWithoutAmr\s*\)",
                "-PmoonshineEngine with -PfdroidWithoutAmr=true",
            ),
            (
                r"if\s*\(\s*engineFree\s*&&\s*linphoneTapNative\s*\)",
                "-PlinphoneTapNative with -PengineFree",
            ),
            (
                r"if\s*\(\s*engineFree\s*&&\s*baresipNative\s*\)",
                "-PbaresipNative with -PengineFree",
            ),
        ):
            m = re.search(pattern, app_build)
            if m is None or "GradleException" not in app_build[m.end():m.end() + 400]:
                out.append(f"app/build.gradle.kts does not reject {label}")
        if re.search(r"compileOnly\s*\(\s*(libs\.moonshine|\"ai\.moonshine)", app_build):
            out.append("app/build.gradle.kts smuggles Moonshine through compileOnly")
        # #834 NPU captions gating: exactly one Nemotron catalog (the NPU service
        # tree behind -PnpuCaptions, else the empty stub - never a CPU
        # catalog), the pinned QNN sherpa AAR only behind that switch, the
        # switch rejected with engineFree / F-Droid / Moonshine, release tasks
        # allowed with it, and the two lab flags of the unfinished feature gone.
        for needle, guard in (
            ('"src/nemotronNpu/java"', "if (nemotronNpu)"),
            ('"src/nemotronStub/java"', "else"),
        ):
            idx = app_build.find(needle)
            if idx < 0:
                out.append(f"app/build.gradle.kts does not add {needle}")
            else:
                window = app_build[max(0, idx - 300):idx]
                if guard not in window:
                    out.append(f"{needle} is not behind the {guard} source-set split")
        sherpa_indexes = [
            m.start()
            for m in re.finditer(re.escape("sherpaQnnAar!!"), app_build)
        ]
        if not sherpa_indexes:
            out.append("app/build.gradle.kts no longer declares the pinned sherpa AAR for the NPU build")
        for idx in sherpa_indexes:
            window = app_build[max(0, idx - 800):idx]
            if "if (nemotronNpu)" not in window:
                out.append("the pinned sherpa AAR is not guarded by if (nemotronNpu)")
        if "nemotronNpu && (engineFree" not in app_build:
            out.append("app/build.gradle.kts does not reject -PnpuCaptions with -PengineFree")
        if "nemotronNpu && gradle.startParameter.taskNames" in app_build:
            out.append("app/build.gradle.kts still refuses release tasks with -PnpuCaptions")
        if re.search(r"nemotronNpu\s*&&\s*variant\.buildType\s*==\s*\"release\"", app_build):
            out.append("app/build.gradle.kts disables release variants with -PnpuCaptions")
        if re.search(r"compileOnly\s*\(\s*files\(sherpaQnnAar", app_build):
            out.append("app/build.gradle.kts smuggles the sherpa AAR through compileOnly")
        if "providers.gradleProperty(\"nemotronSherpaAar\")" not in app_build:
            out.append("app/build.gradle.kts no longer rejects the removed -PnemotronSherpaAar")

    module_build = _text(root, MODULE_BUILD)
    if module_build is None:
        out.append(f"missing {MODULE_BUILD}")
    else:
        module_code = _strip_comments(module_build)
        linphone_indexes = [m.start() for m in re.finditer(re.escape("libs.linphone.sdk"), module_code)]
        if not linphone_indexes:
            out.append("engine-linphone/build.gradle.kts no longer declares libs.linphone.sdk")
        for index in linphone_indexes:
            if not _inside_absence_guard(module_code, index):
                out.append(
                    "engine-linphone/build.gradle.kts libs.linphone.sdk is not guarded "
                    "by the engineFree-absence guard"
                )

    main_dir = root / APP_MAIN
    if not main_dir.is_dir():
        out.append(f"missing {APP_MAIN}")
    else:
        for path in sorted(main_dir.rglob("*")):
            if not path.is_file() or path.suffix not in (".kt", ".java"):
                continue
            text = path.read_text(encoding="utf-8", errors="replace")
            rel = path.relative_to(root)
            if LANGUAGE_IMPORT.search(text):
                out.append(f"{rel}: org.linphone import outside engineFull")
            if BARESIP_IMPORT.search(text):
                out.append(f"{rel}: :engine-baresip import outside engineFull")
            if MLKIT_IMPORT.search(text):
                out.append(f"{rel}: com.google.mlkit import outside mlkitFull")
            for n in _token_lines(text, "org.linphone.", LANGUAGE_IMPORT):
                out.append(f"{rel}:{n}: org.linphone reference outside engineFull")
            for n in _token_lines(text, "org.evensteven.phone.sip.baresip.", BARESIP_IMPORT):
                out.append(f"{rel}:{n}: :engine-baresip reference outside engineFull")
            for n in _token_lines(text, "com.google.mlkit.", MLKIT_IMPORT):
                out.append(f"{rel}:{n}: com.google.mlkit reference outside mlkitFull")
            if MOONSHINE_IMPORT.search(text):
                out.append(f"{rel}: ai.moonshine import outside moonshineFull")
            for n in _token_lines(text, "ai.moonshine.", MOONSHINE_IMPORT):
                out.append(f"{rel}:{n}: ai.moonshine reference outside moonshineFull")
            if SYSTEM_LOAD_CALL in text:
                for n, line in enumerate(text.splitlines(), 1):
                    if SYSTEM_LOAD_CALL in line:
                        out.append(f"{rel}:{n}: System.load( native loading outside engineFull")
            if rel != G_ALLOWLIST:
                for tok in ENGINE_KIND_TOKENS:
                    for n, line in enumerate(text.splitlines(), 1):
                        if tok in line:
                            out.append(f"{rel}:{n}: engine-kind branch above the port {tok}")

    # app/src/test is compiled in BOTH variants: any engine-only import there
    # breaks -PengineFree unit-test compilation (ccpump defect 1 on #549).
    # Engine-dependent tests belong in app/src/engineFullTest.
    test_dir = root / "app/src/test"
    if test_dir.is_dir():
        for path in sorted(test_dir.rglob("*")):
            if not path.is_file() or path.suffix not in (".kt", ".java"):
                continue
            text = path.read_text(encoding="utf-8", errors="replace")
            rel = path.relative_to(root)
            if LANGUAGE_IMPORT.search(text):
                out.append(f"{rel}: org.linphone import in always-compiled test source")
            if BARESIP_IMPORT.search(text):
                out.append(f"{rel}: :engine-baresip import in always-compiled test source")
            for n in _token_lines(text, "org.linphone.", LANGUAGE_IMPORT):
                out.append(f"{rel}:{n}: org.linphone reference in always-compiled test source")
            for n in _token_lines(text, "org.evensteven.phone.sip.baresip.", BARESIP_IMPORT):
                out.append(f"{rel}:{n}: :engine-baresip reference in always-compiled test source")

    # #834: ML Kit is Android-only and opt-in. The shared test and
    # instrumented trees compile in BOTH variants, so a Google import there
    # breaks the default build - only src/mlkitFull may name it.
    # K24: the variant trees that still compile in every build are scanned too.
    for extra in (
        root / "app/src/test",
        root / "app/src/androidTest",
        root / "app/src/engineFullTest",
        root / "app/src/testDebug",
        root / "app/src/androidTestDebug",
    ):
        if not extra.is_dir():
            continue
        for path in sorted(extra.rglob("*.kt")):
            text = path.read_text(encoding="utf-8", errors="replace")
            rel = path.relative_to(root)
            if MLKIT_IMPORT.search(text):
                out.append(f"{rel}: com.google.mlkit import in always-compiled test source")
            for n in _token_lines(text, "com.google.mlkit.", MLKIT_IMPORT):
                out.append(f"{rel}:{n}: com.google.mlkit reference in always-compiled test source")
            if SYSTEM_LOAD_CALL in text:
                for n, line in enumerate(text.splitlines(), 1):
                    if SYSTEM_LOAD_CALL in line:
                        out.append(f"{rel}:{n}: System.load( native loading in always-compiled test source")

    # K24: testDebug/androidTestDebug also compile in every variant: no engine
    # imports there (engineFullTest is engine-only by design and exempt).
    for extra in (root / "app/src/testDebug", root / "app/src/androidTestDebug"):
        if not extra.is_dir():
            continue
        for path in sorted(extra.rglob("*.kt")):
            text = path.read_text(encoding="utf-8", errors="replace")
            rel = path.relative_to(root)
            if LANGUAGE_IMPORT.search(text):
                out.append(f"{rel}: org.linphone import in always-compiled test source")
            if BARESIP_IMPORT.search(text):
                out.append(f"{rel}: :engine-baresip import in always-compiled test source")

    engine_full = root / ENGINE_FULL
    module_engine_path = root / MODULE_ENGINE
    if not module_engine_path.is_file():
        out.append(f"missing {MODULE_ENGINE}")
    elif not LANGUAGE_IMPORT.search(module_engine_path.read_text(encoding="utf-8", errors="replace")):
        out.append("engine-linphone LinphoneEngine.kt no longer imports org.linphone")
    if engine_full.is_dir():
        for path in sorted(engine_full.rglob("*.kt")):
            text = path.read_text(encoding="utf-8", errors="replace")
            rel = path.relative_to(root)
            for n, line in enumerate(text.splitlines(), 1):
                if REVERSE_LAYER_IMPORT.search(line):
                    out.append(f"{rel}:{n}: engineFull reverse-layer import {line.strip()!r}")
    module_src = root / MODULE_SRC
    if module_src.is_dir():
        for path in sorted(module_src.rglob("*.kt")):
            text = path.read_text(encoding="utf-8", errors="replace")
            rel = path.relative_to(root)
            for n, line in enumerate(text.splitlines(), 1):
                if REVERSE_LAYER_IMPORT.search(line):
                    out.append(f"{rel}:{n}: engine-linphone reverse-layer import {line.strip()!r}")

    def service_entries(text):
        return [
            line.strip()
            for line in text.splitlines()
            if line.strip() and not line.strip().startswith("#")
        ]

    app_service_text = _text(root, APP_SERVICE)
    if app_service_text is None:
        out.append(f"missing {APP_SERVICE}")
    else:
        entries = service_entries(app_service_text)
        if entries != [BARESIP_PROVIDER]:
            out.append(
                f"{APP_SERVICE} must register exactly {BARESIP_PROVIDER} once, "
                f"found {entries}"
            )
        if LINPHONE_PROVIDER in entries:
            out.append(
                f"{APP_SERVICE} must NOT register the linphone provider "
                f"{LINPHONE_PROVIDER} (module-side :engine-linphone owns it)"
            )
    module_service_text = _text(root, MODULE_SERVICE)
    if module_service_text is None:
        out.append(f"missing {MODULE_SERVICE}")
    else:
        entries = service_entries(module_service_text)
        if entries != [LINPHONE_PROVIDER]:
            out.append(
                f"{MODULE_SERVICE} must register exactly {LINPHONE_PROVIDER} once, "
                f"found {entries}"
            )
    allowed_services = [
        root / APP_SERVICE,
        root / MODULE_SERVICE,
        root / SIPAPI_TEST_SERVICE,
    ]
    allowed_resolved = {p.resolve() for p in allowed_services if p.is_file()}
    for path in sorted(root.rglob("META-INF/services/*")):
        if not path.is_file():
            continue
        # Generated build outputs copy the service file legitimately; only
        # source registrations count (ccpump #813 c1 defect 1).
        if {".git", "build", ".gradle"} & set(path.parts):
            continue
        if path.name != SERVICE_REL.name:
            continue
        if path.resolve() in allowed_resolved:
            continue
        out.append(
            f"duplicate provider service outside allowed roots "
            f"(app engineFull resources, :engine-linphone resources, sip-api "
            f"test resources): {path.relative_to(root)}"
        )
    app_src = root / "app/src"
    if app_src.is_dir():
        for path in sorted(app_src.rglob("libbaresip*.so")):
            rel = path.relative_to(root)
            if "jniLibs" in rel.parts:
                out.append(f"{rel}: native creep libbaresip under jniLibs")
    for scope in SMUGGLE_SCOPES:
        for v in _smuggle_lines(root, scope):
            out.append(v)

    manifest = _text(root, ENGINE_FREE_MANIFEST)
    if manifest is None:
        out.append(f"missing {ENGINE_FREE_MANIFEST}")
    else:
        if ".telecom.VoipConnectionService" not in manifest:
            out.append("engineFree manifest does not target .telecom.VoipConnectionService")
        if 'android:enabled="false"' not in manifest:
            out.append("engineFree manifest does not disable the VoIP ConnectionService")
        if 'tools:node="replace"' not in manifest:
            out.append('engineFree manifest does not use tools:node="replace"')

    proguard = _text(root, PROGUARD)
    if proguard is None:
        out.append(f"missing {PROGUARD}")
    elif "implements org.evensteven.phone.sip.SipEngineFactoryProvider" not in proguard:
        out.append("proguard-rules.pro has no keep rule for discovered SIP providers")

    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--root", default=".", help="repository root")
    args = ap.parse_args(argv)
    found = problems(Path(args.root))
    for problem in found:
        print("VIOLATION " + problem)
    print(f"engine-free-boundary: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
