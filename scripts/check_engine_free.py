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
    """Line numbers (1-based) whose text contains token, skipping import lines."""
    hits = []
    for n, line in enumerate(text.splitlines(), 1):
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
            r'include\s*\(\s*":engine-baresip"\s*\)', settings_code)]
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
        linphone_indexes = [m.start() for m in re.finditer(re.escape('project(":engine-linphone")'), app_code)]
        if not linphone_indexes:
            out.append('app/build.gradle.kts no longer declares project(":engine-linphone")')
        for index in linphone_indexes:
            if not _inside_absence_guard(app_code, index):
                out.append(":engine-linphone dependency is not guarded by if (!engineFree)")
        baresip_indexes = [m.start() for m in re.finditer(re.escape('project(":engine-baresip")'), app_code)]
        if not baresip_indexes:
            out.append('app/build.gradle.kts no longer declares project(":engine-baresip")')
        for index in baresip_indexes:
            if not _inside_absence_guard(app_code, index):
                out.append(":engine-baresip dependency is not guarded by if (!engineFree)")
        if "src/engineFull/java" not in app_build:
            out.append("app/build.gradle.kts does not add src/engineFull/java")
        else:
            src_indexes = [m.start() for m in re.finditer(re.escape("src/engineFull/java"), app_code)]
            for index in src_indexes:
                if not _inside_absence_guard(app_code, index):
                    out.append("src/engineFull/java is not guarded by if (!engineFree)")
        if "src/engineFree/AndroidManifest.xml" not in app_build:
            out.append("app/build.gradle.kts does not register the engineFree manifest overlay")
        if "merges +=" not in app_build or str(SERVICE_REL) not in app_build:
            out.append("app/build.gradle.kts does not merge the provider service files")
        for m in re.finditer(r"jniLibs\.srcDir\(", app_code):
            if not _inside_baresip_native_guard(app_code, m.start()):
                line_no = app_code.count("\n", 0, m.start()) + 1
                out.append(
                    f"app/build.gradle.kts:{line_no}: "
                    "jniLibs.srcDir outside the baresipNative guard"
                )
        build_lines = app_build.splitlines()
        for n, line in enumerate(build_lines, 1):
            if "pickFirst" in line:
                window = "\n".join(build_lines[n - 1 : n + 8])
                if "libbaresip" in window:
                    out.append(
                        f"app/build.gradle.kts:{n}: packaging pickFirst mentions libbaresip"
                    )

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
            for n in _token_lines(text, "org.linphone.", LANGUAGE_IMPORT):
                out.append(f"{rel}:{n}: org.linphone reference outside engineFull")
            for n in _token_lines(text, "org.evensteven.phone.sip.baresip.", BARESIP_IMPORT):
                out.append(f"{rel}:{n}: :engine-baresip reference outside engineFull")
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
