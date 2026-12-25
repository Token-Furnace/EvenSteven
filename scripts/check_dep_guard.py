#!/usr/bin/env python3
"""Static Gradle dependency guard for the cellular (Play-independent) base.

Issue #12: the base app must not transitively pull optional SIP-engine
artifacts (Linphone SDK, baresip native port) into the APK that ships for a
user who only wants SIM/cellular calling (README.md "Install only what you
use"; AGENTS.md "Modularity is required").

Designated base module (default ``--base :shell``), determined from the tree:
  * settings.gradle.kts:30 includes :shell/:shell-ui/:shell-settings
    unconditionally; :app and the feature modules are only included when
    -PshellOnly is absent (settings.gradle.kts:31-34).
  * shell/build.gradle.kts is an android.application module with the same
    applicationId as the full app (org.evensteven.phone), i.e. it is the
    standalone/base variant of the shipped app.
  * CI already treats it that way: "Verify the standalone shell" runs
    ``gradle -PshellOnly :shell:dependencies ... releaseRuntimeClasspath``
    and scripts/check_shell.py rejects linphone coordinates, :app/:feature*
    projects and .aar carriers in that resolved tree.
:shell's project closure today is :shell -> :shell-ui -> :shell-settings
-> :core-model (pure JVM leaf; ThemeMode moved there in #409).

:app is deliberately NOT the default base: it is the full engine app and
legitimately depends on the engine modules today (:engine-baresip /
:engine-linphone behind if (!engineFree), app/build.gradle.kts:364-366; the
Linphone SDK AAR itself is declared module-side in
engine-linphone/build.gradle.kts:29-34 behind the engineFree-absence guard;
README.md:22 "Linphone and the Tailscale bridge still ship in the APK").
Guarding :app by default would flag that legitimate full build. Its engine
deps are therefore reported as NOTE (informational), not VIOLATION. Use
``--base :app`` to designate a different base module once engines have been
extracted from it; the same rules then apply to :app's closure.

Rules (static, lexical; no Gradle invocation, read-only):
  FAIL (exit 1) if a module in the base closure, in a configuration that
  ships in the base APK (implementation/api/runtimeOnly and flavour/release
  equivalents; unknown configurations are fail-closed as "assumed shipping";
  test*, *compileOnly* and debug*-only configurations do not ship in the
  release base and are NOTE-only):
    * declares an engine artifact: a version-catalog alias or string
      coordinate whose group/name/alias contains "linphone" or "baresip"
      (covers org.linphone:linphone-sdk-android and the
      com.example.linphone:linphone-sdk spelling), or an engine-token file;
    * declares project(":engine-...") / any engine-named module
      (last/any path segment is "engine", "engine-*" or "*engine", or
      contains linphone/baresip);
    * declares a shipping local .aar file (opaque carrier; mirrors
      check_shell.py's resolved-deps rule);
    * declares a shipping project() that is not in settings.gradle.kts
      (fail closed: a base dependency the checker cannot inspect).
  The project graph is followed transitively from the base module(s)
  through shipping project() deps, so an engine dep in a library the base
  depends on is caught at the declaring file:line with its chain.
  A catalog entry or maven repository alone is not a violation: only a
  base-closure declaration that resolves through it is (that is what pulls
  the artifact into the base APK).

Google (FCM) confinement (optional Google push module): any shipping
declaration of com.google.firebase* / com.google.android.gms* -- by catalog
alias, libs.findLibrary alias, or literal coordinate -- is a VIOLATION unless
its module's every settings include(...) sits inside `if (... gradleProperty
("NAME") ...) { }` blocks AND every project dependency reaching that module
from another module sits inside a guard testing one of those properties.
`val googlePush = providers.gradleProperty("googlePush").isPresent` bindings
are followed, as are issue-#708 value-semantics bindings (`val googlePushRaw =
providers.gradleProperty("googlePush").orNull` plus `val googlePush = when {
... }` reading the raw val, resolved transitively). A declaration itself may also carry the opt-in guard (e.g. a
project dependency inside `if (googlePush) { }`). The token set is broad on
purpose: com.google.firebase, com.google.android.gms, com.google.android.gcm,
firebase, play-services, embedded-fcm/embedded_fcm and google-push, matching
module names, catalog aliases, files and string bindings too. A Google
artifact in the base closure, or under root subprojects/allprojects, is
always a violation. This proves statically that the default build (no
properties) has no Google artifact.

Covered indirection (#12 audit): string-form catalog entries
(`alias = "g:n:v"`), `libs.findLibrary("alias")`, .aar via `fileTree(...)`,
simple `val NAME = <dep expression>` bindings (an unresolvable bare
identifier in a shipping configuration is an error, exit 2), payload-
bearing unknown/custom configurations (fail closed via classify_config),
Groovy space-form declarations, root `subprojects{}`/`allprojects{}`
dependencies (applied to the base, so shipping engine payloads there are
violations; a plain root `dependencies{}` stays a NOTE), and engine-
module names by prefix/suffix (`engine*`, `*engine`). Constructs the
parser cannot follow -- a settings `projectDir` remap or a build file's
`apply(from ...)` local script -- are input errors (exit 2), never a
silent pass.

Limitations: lexical parse of settings.gradle.kts, every included module's
build.gradle.kts/build.gradle and gradle/libs.versions.toml. No Gradle
variant/configuration resolution, platform()/BOM expansion, dependency
substitution, init scripts, dynamic/version-catalog accessor generation
beyond alias->coordinate lookup, or conditional (e.g. -PshellOnly,
smsRoleProof) evaluation. Transitive pull-in through a non-project external
artifact's own POM/Gradle metadata is not visible statically; pair this
with check_shell.py/check_base_modules.py on resolved deps/artifacts (CI).

Exit codes mirror scripts/check_shell.py: 0 = PASS, 1 = VIOLATION(s),
2 = input missing/unreadable (never a fake pass).

Usage:
  python3 scripts/check_dep_guard.py [ROOT] [--base :shell]...

Push-module isolation (#19 slice 4) lives here because this guard owns
cross-module reachability: only :app may declare project(":feature-push-android")
-- :data or any other module wiring the Android push adapter FAILs in any
configuration, root subprojects{}/allprojects{} included. :feature-push-android's
own dependency set (exact [':feature-push'], so gaining :data/:app FAILs) stays
owned by scripts/check_push_android.py, the guard that already checks that
module's build file; this rule owns the dependents, not the module itself.

"""

import argparse
import re
import sys
from pathlib import Path

try:  # Python 3.11+
    import tomllib
except ImportError:  # pragma: no cover - regex fallback below
    tomllib = None

DEFAULT_BASES = (":shell",)
STRONG_ENGINE_WORDS = ("linphone", "baresip")
GOOGLE_GROUPS = ("com.google.firebase", "com.google.android.gms", "com.google.mlkit")
# Broad Google push tokens (union of the two slice-7 guard proposals): the
# free/default build must contain none of them. Google push is an OPTIONAL
# module that only a Google build variant may put on its classpath.
GOOGLE_PUSH_TOKENS = (
    "com.google.firebase",      # all Firebase, incl. firebase-messaging
    "com.google.android.gms",    # Play services / GMS
    "com.google.android.gcm",    # legacy GCM
    "com.google.mlkit",         # ML Kit (GenAI ASR engine, #834)
    "firebase",                 # local aar/file names, bare module names
    "play-services",
    "embedded-fcm", "embedded_fcm",  # UnifiedPush's FCM-backed distributor
    "google-push",
    "mlkit",                    # module/alias/file spellings of ML Kit
    "genai-speech-recognition",
)
KNOWN_DECL = {
    "implementation", "api", "runtimeonly", "runtime", "compileonly",
    "compileonlyapi", "kapt", "annotationprocessor",
}
KEYWORDS = {"if", "else", "for", "while", "when", "return", "exclude",
            "include", "content", "module", "project"}


# --------------------------------------------------------------------------
# small text helpers
# --------------------------------------------------------------------------

def strip_comments(text):
    """Blank // and /* */ comments outside strings, preserving line count."""
    out = []
    i, n = 0, len(text)
    quote = None
    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if quote:
            out.append(c)
            if c == "\\" and nxt:
                out.append(nxt)
                i += 2
                continue
            if c == quote:
                quote = None
            i += 1
            continue
        if c in ("'", '"'):
            quote = c
            out.append(c)
            i += 1
        elif c == "/" and nxt == "/":
            while i < n and text[i] != "\n":
                out.append(" ")
                i += 1
        elif c == "/" and nxt == "*":
            out.append("  ")
            i += 2
            while i + 1 < n and text[i:i + 2] != "*/":
                out.append("\n" if text[i] == "\n" else " ")
                i += 1
            if i + 1 < n:
                out.append("  ")
                i += 2
        else:
            out.append(c)
            i += 1
    return "".join(out)


def paren_depth_delta(seg):
    depth, quote = 0, None
    i = 0
    while i < len(seg):
        c = seg[i]
        if quote:
            if c == "\\":
                i += 1
            elif c == quote:
                quote = None
        elif c in ("'", '"'):
            quote = c
        elif c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
        i += 1
    return depth


def has_engine_token(text):
    low = text.lower()
    if any(w in low for w in STRONG_ENGINE_WORDS):
        return True
    return bool(re.search(r"(^|[^a-z0-9])engine[-_.]", low)) or \
        bool(re.search(r"[-_.]engine([^a-z0-9]|$)", low)) or low == "engine"


def is_engine_module(path):
    parts = [p for p in path.split(":") if p]
    for part in parts:
        low = part.lower()
        if any(w in low for w in STRONG_ENGINE_WORDS):
            return True
        if low.startswith("engine") or low.endswith("engine"):
            return True
    return False


def is_google_group(group):
    """True for com.google.firebase/com.google.android.gms and sub-groups."""
    g = group.lower()
    return any(g == p or g.startswith(p + ".") for p in GOOGLE_GROUPS)


def has_google_push_token(text):
    """True when [text] names any Google push artifact (broad token set)."""
    low = text.lower()
    return any(w in low for w in GOOGLE_PUSH_TOKENS)


def is_google_push_module(path):
    """True when a project path names a Google push module."""
    for part in (p for p in path.split(":") if p):
        low = part.lower()
        if any(w in low for w in ("firebase", "gms", "fcm", "mlkit")):
            return True
        if "google" in low and "push" in low:
            return True
    return False


def classify_config(config):
    """Return (ships_in_release_base, label). Fail closed on unknowns."""
    low = config.lower()
    if "test" in low:
        return False, "non-shipping(test)"
    if low.startswith("compileonly"):
        return False, "non-shipping(compileOnly; not in APK)"
    if low.startswith("debug"):
        return False, "non-shipping(debug-only)"
    if low in ("implementation", "api", "runtimeonly", "runtime"):
        return True, "shipping"
    if low.endswith("implementation") or low.endswith("runtimeonly") or \
            low.endswith("api"):
        return True, "shipping(flavour/release)"
    if low in ("kapt", "annotationprocessor"):
        return False, "non-shipping(codegen/processor)"
    return True, "shipping(assumed-unknown-config)"


def is_decl_config(config):
    low = config.lower()
    if low in KEYWORDS:
        return False
    return low in KNOWN_DECL or low.endswith(
        ("implementation", "runtimeonly")) or low.endswith("api") or \
        "test" in low


# --------------------------------------------------------------------------
# parsing: settings, catalog, build files
# --------------------------------------------------------------------------

def parse_settings(text):
    modules = []
    for m in re.finditer(r"\binclude\s*\((.*?)\)", text, re.S):
        for q in re.findall(r"""["'](:[^"']*)["']""", m.group(1)):
            q = q.rstrip(":") if q != ":" else q
            if q not in modules:
                modules.append(q)
    name_m = re.search(r'rootProject\.name\s*=\s*"([^"]+)"', text)
    return modules, (name_m.group(1) if name_m else None)


def _norm_key(key):
    return key.lower().replace("_", "-")


def parse_catalog(path):
    """alias -> (group, name, first_line). Regex path used if tomllib absent
    or unparsable, so a bad catalog never silently passes."""
    raw = path.read_text(errors="replace")
    lines_of = {}
    for no, line in enumerate(raw.splitlines(), 1):
        m = re.match(r"\s*([A-Za-z0-9_.\-]+)\s*=", line)
        if m:
            lines_of.setdefault(_norm_key(m.group(1)), no)
    result = {}
    if tomllib is not None:
        try:
            data = tomllib.loads(raw)
            for alias, spec in (data.get("libraries") or {}).items():
                if isinstance(spec, str):
                    parts = spec.split(":")
                    if len(parts) >= 2:
                        result[_norm_key(alias)] = (parts[0], parts[1],
                                                    lines_of.get(_norm_key(alias)))
                    continue
                if not isinstance(spec, dict):
                    continue
                group, name = spec.get("group", ""), spec.get("name", "")
                if not group and ":" in str(spec.get("module", "")):
                    group, name = str(spec["module"]).split(":", 1)
                result[_norm_key(alias)] = (str(group), str(name),
                                            lines_of.get(_norm_key(alias)))
            return result
        except Exception:
            pass  # fall through to regex; broken TOML still scanned lexically
    section = None
    for line in raw.splitlines():
        s = line.strip()
        if s.startswith("["):
            section = s.strip("[]")
            continue
        if section != "libraries":
            continue
        sm = re.match(r'([A-Za-z0-9_.\-]+)\s*=\s*"([^"]+)"', s)
        if sm and ":" in sm.group(2):
            gname = sm.group(2).split(":")
            result[_norm_key(sm.group(1))] = (gname[0], gname[1],
                                              lines_of.get(_norm_key(sm.group(1))))
            continue
        m = re.match(r"([A-Za-z0-9_.\-]+)\s*=\s*\{(.*)\}", s)
        if not m:
            continue
        body = m.group(2)
        g = re.search(r'group\s*=\s*"([^"]*)"', body)
        nm = re.search(r'name\s*=\s*"([^"]*)"', body)
        mod = re.search(r'module\s*=\s*"([^"]*):([^"]*)"', body)
        if mod and not g:
            g, nm = mod, mod
            group, name = mod.group(1), mod.group(2)
        else:
            group = g.group(1) if g else ""
            name = nm.group(1) if nm else ""
        result[_norm_key(m.group(1))] = (group, name,
                                         lines_of.get(_norm_key(m.group(1))))
    return result


class Decl:
    __slots__ = ("config", "line", "text", "projects", "aliases", "files",
                 "strings", "engine_reasons", "google_reasons", "triple",
                 "applied_all", "unresolved")

    def __init__(self, config, line, text):
        self.config, self.line, self.text = config, line, text
        self.projects = re.findall(
            r'project\s*\(\s*(?:path\s*=\s*)?["\']([^"\']+)["\']', text)
        self.aliases = []
        for a in re.findall(r"\blibs\.([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)*)",
                            text):
            if a.split(".")[0].lower() in ("plugins", "versions"):
                continue
            self.aliases.append(a)
        self.files = []
        for fm in re.finditer(r"\bfiles?\s*\(([^)]*)\)", text):
            self.files += re.findall(r"""["']([^"']+)["']""", fm.group(1))
        self.strings = re.findall(r"""["']([^"']+)["']""", text)
        # libs.findLibrary("alias") indirection means the same as libs.alias.
        for a in re.findall(r'findLibrary\s*\(\s*["\']([^"\']+)["\']', text):
            self.aliases.append(a)
        # An .aar pulled in through fileTree(...) is an opaque carrier
        # even though no files(...) call appears.
        if "fileTree" in text:
            for s in self.strings:
                if s.lower().endswith(".aar") and s not in self.files:
                    self.files.append(s)
        self.engine_reasons = []
        self.google_reasons = []
        self.triple = ""  # resolved coordinates, filled by caller
        self.applied_all = False  # inside root subprojects{}/allprojects{}
        self.unresolved = False  # bare-identifier arg with no val binding


def _block_spans(clean_text, keyword):
    """(start, end) spans of each `keyword { ... }` block in clean_text."""
    spans = []
    for m in re.finditer(rf"\b{keyword}\s*\{{", clean_text):
        i = m.end()
        depth, quote = 1, None
        while i < len(clean_text) and depth:
            c = clean_text[i]
            if quote:
                if c == "\\":
                    i += 1
                elif c == quote:
                    quote = None
            elif c in ("'", '"'):
                quote = c
            elif c == "{":
                depth += 1
            elif c == "}":
                depth -= 1
                if depth == 0:
                    break
            i += 1
        spans.append((m.start(), i))
    return spans


def _cond_props(cond, bindings):
    """property -> required_present for a guard condition.

    `gradleProperty("p").isPresent` needs p set; `!...gradleProperty("p")`
    (or `!bound`) needs it unset. A `!` only counts when no `&&`/`||` sits
    between it and the expression.
    """
    props = {}

    def record(prop, pos):
        prefix = cond[:pos]
        bang = prefix.rfind("!")
        negated = bang >= 0 and not re.search(r"&&|\|\|", prefix[bang:])
        props[prop] = props.get(prop, True) and not negated

    for m in re.finditer(r'gradleProperty\(\s*["\']([\w.-]+)["\']\s*\)',
                         cond):
        record(m.group(1), m.start())
    for m in re.finditer(r"[A-Za-z_]\w*", cond):
        if m.group(0) in bindings:
            record(bindings[m.group(0)], m.start())
    return props


def if_property_spans(text):
    """(start_line, end_line, {property: required_present}) per guarded
    `if (...) { ... }` block.

    Directly (`if (providers.gradleProperty("googlePush").isPresent)`) or
    through a file-local binding (`val googlePush = providers.gradleProperty(
    "googlePush").isPresent; if (googlePush) { ... }`). Spans are 1-based
    line ranges over [text]; the checker never evaluates the condition, it
    only records which property, and which polarity, a block depends on.
    """
    bindings = {}
    for m in re.finditer(r"\b(?:val|var)\s+([A-Za-z_]\w*)\s*=\s*([^\n]*)",
                         text):
        pm = re.search(r'gradleProperty\(\s*["\']([\w.-]+)["\']\s*\)',
                       m.group(2))
        if pm:
            bindings[m.group(1)] = pm.group(1)
    # Issue #708 value-semantics form: `val googlePush = when { ... }`
    # whose branches read a property-bound raw val (googlePushRaw)
    # inherit that property's binding, so `if (googlePush)` guards
    # resolve to the underlying Gradle property like the presence form.
    for m in re.finditer(r"\b(?:val|var)\s+([A-Za-z_]\w*)\s*=\s*when\s*\{",
                         text):
        i, depth = m.end() - 1, 0
        while i < len(text):
            if text[i] == "{":
                depth += 1
            elif text[i] == "}":
                depth -= 1
                if depth == 0:
                    break
            i += 1
        body = text[m.end():i]
        # Only branch CONDITIONS may create the binding, and only with
        # value-semantics polarity (ccpump #727 defect): a bound name
        # mentioned in a throw-message string or comment, constant
        # branches, or an inverted when (null -> true) must NOT bind.
        conds = []
        for line in body.splitlines():
            stripped = line.strip()
            if stripped.startswith("//") or "->" not in stripped:
                continue
            cond, result = stripped.split("->", 1)
            conds.append((cond, result.strip()))

        def _branch_result(cond_sub, want):
            return any(
                cond_sub in cond and result == want
                for cond, result in conds
            )

        if not (_branch_result("== null", "false")
                and _branch_result("isEmpty()", "true")
                and _branch_result('equals("true"', "true")
                and _branch_result('equals("false"', "false")):
            continue
        # Exact canonical shape only (ccpump r2/r1 on #727): every
        # branch must be one of the four canonical condition/result
        # pairs or a throwing else. Any extra branch - always-true,
        # permissive catch-all, or truthy non-literal result such as
        # `!false` / `"true".toBoolean()` - makes the canonical
        # branches dead or accepts invalid values, so it must not bind.
        def _canonical(cond, result):
            # Anchored exact patterns (ccpump #727 r1): a canonical
            # substring inside a negated/compound condition is NOT
            # canonical and must not bind.
            c = cond.strip()
            if c == "else":
                return result.startswith("throw")
            if re.fullmatch(r"googlePushRaw\s*==\s*null", c):
                return result == "false"
            if re.fullmatch(r"googlePushRaw\.isEmpty\(\)", c):
                return result == "true"
            if re.fullmatch(
                    r'googlePushRaw\.equals\("true",\s*ignoreCase\s*=\s*true\)', c):
                return result == "true"
            if re.fullmatch(
                    r'googlePushRaw\.equals\("false",\s*ignoreCase\s*=\s*true\)', c):
                return result == "false"
            return False

        if len(conds) != 5 or not all(_canonical(c, r) for c, r in conds):
            continue
        for bound_name, prop in list(bindings.items()):
            if any(re.search(rf"\b{re.escape(bound_name)}\b", cond)
                   for cond, _ in conds):
                bindings[m.group(1)] = prop
    spans = []
    for m in re.finditer(r"\bif\s*\(", text):
        i, depth = m.end() - 1, 0
        while i < len(text):
            if text[i] == "(":
                depth += 1
            elif text[i] == ")":
                depth -= 1
                if depth == 0:
                    break
            i += 1
        j = i + 1
        while j < len(text) and text[j].isspace():
            j += 1
        if j >= len(text) or text[j] != "{":
            continue
        k, depth = j, 0
        while k < len(text):
            if text[k] == "{":
                depth += 1
            elif text[k] == "}":
                depth -= 1
                if depth == 0:
                    break
            k += 1
        props = _cond_props(text[m.start():j], bindings)
        if props:
            spans.append((text.count("\n", 0, m.start()) + 1,
                          text.count("\n", 0, k) + 1, props))
    return spans


def enclosing_props(text, line):
    """Merged {property: required_present} of the guarded if-blocks at [line]."""
    props = {}
    for start, end, ps in if_property_spans(text):
        if start <= line <= end:
            for prop, present in ps.items():
                props[prop] = props.get(prop, True) and present
    return props


def gated_modules(settings_text):
    """module -> {property: required_present} when every include(...) of it
    sits inside property-guarded if-blocks; module -> None when included
    unguarded.

    A module is only present in a build when all its guard properties match
    their polarity (e.g. -PgooglePush set, shellOnly unset).
    """
    spans = if_property_spans(settings_text)
    gated = {}
    for m in re.finditer(r"\binclude\s*\((.*?)\)", settings_text, re.S):
        line = settings_text.count("\n", 0, m.start()) + 1
        props = {}
        for start, end, ps in spans:
            if start <= line <= end:
                for prop, present in ps.items():
                    props[prop] = props.get(prop, True) and present
        for q in re.findall(r"""["'](:[^"']*)["']""", m.group(1)):
            q = q.rstrip(":") if q != ":" else q
            if q not in gated:
                gated[q] = dict(props) if props else None
            elif gated[q] is not None:
                if not props:
                    gated[q] = None
                else:
                    for prop, present in props.items():
                        gated[q][prop] = gated[q].get(prop, True) and present
    return gated


def gated_label(props):
    """-PgooglePush and no -PshellOnly from a property->present map (or a
    plain iterable of required-present names)."""
    if not isinstance(props, dict):
        props = {prop: True for prop in props}
    parts = [f"-P{p}" for p in sorted(props) if props[p]]
    parts += [f"no -P{p}" for p in sorted(props) if not props[p]]
    return " and ".join(parts)


def dependencies_blocks(clean_text):
    """Yield (applied_all, list[(lineno, line)]) per dependencies block.

    applied_all marks blocks nested in a root `subprojects {}` /
    `allprojects {}` wrapper: their declarations apply to EVERY module,
    including the base, so they must not be treated as root-only."""
    wrapper_spans = _block_spans(clean_text, "subprojects") + \
        _block_spans(clean_text, "allprojects")
    blocks = []
    for m in re.finditer(r"\bdependencies\s*\{", clean_text):
        i = m.end()  # just past '{'
        depth, quote, start = 1, None, m.end()
        while i < len(clean_text) and depth:
            c = clean_text[i]
            if quote:
                if c == "\\":
                    i += 1
                elif c == quote:
                    quote = None
            elif c in ("'", '"'):
                quote = c
            elif c == "{":
                depth += 1
            elif c == "}":
                depth -= 1
                if depth == 0:
                    break
            i += 1
        body = clean_text[start:i]
        first_line = clean_text.count("\n", 0, start) + 1
        applied_all = any(s <= m.start() <= e for s, e in wrapper_spans)
        blocks.append((applied_all, [(first_line + n, ln)
                                     for n, ln in enumerate(body.splitlines())]))
    return blocks


def _has_dep_payload(rest):
    return ("libs." in rest or "project(" in rest or "files(" in rest
            or "fileTree(" in rest
            or bool(re.search(r"""["'][^"']*:[^"']*["']""", rest)))


def parse_build_file(path, catalog):
    text = strip_comments(path.read_text(errors="replace"))
    # Simple `val NAME = <dependency expression>` bindings, file-wide:
    # a declaration through a bare variable must resolve to the same
    # payload it would have had inline.
    bindings = {}
    for ln in text.splitlines():
        bm = re.match(
            r"\s*(?:val|var|def)\s+([A-Za-z_]\w*)"
            r"(?:\s*:\s*[\w.<>?,\s]+?)?\s*=\s*(.+)$", ln)
        if bm:
            bindings[bm.group(1)] = bm.group(2).strip()
    decls = []
    for applied_all, block in dependencies_blocks(text):
        idx = 0
        while idx < len(block):
            lineno, line = block[idx]
            s = line.strip()
            config = rest = None
            m = re.match(r'add\s*\(\s*["\']([^"\']+)["\']\s*,\s*(.*)$', s)
            if m:
                config, rest = m.group(1), m.group(2)
            else:
                m = re.match(r"([A-Za-z_]\w*)\s*\((.*)$", s) or \
                    re.match(r"([A-Za-z_]\w*)\s+(.+)$", s)
                if m and (is_decl_config(m.group(1))
                          or (m.group(1).lower() not in KEYWORDS
                              and m.group(1).lower()
                              not in ("val", "var", "def", "const")
                              and _has_dep_payload(m.group(2)))):
                    # Known configurations, plus unknown/custom configs
                    # carrying a recognizable dependency payload (their
                    # shipping fate is classify_config's fail-closed job).
                    # The space form also covers Groovy declarations
                    # without parentheses.
                    config, rest = m.group(1), m.group(2)
            if config is None:
                idx += 1
                continue
            seg = s
            while paren_depth_delta(seg) > 0 and idx + 1 < len(block):
                idx += 1
                seg += " " + block[idx][1].strip()
            expanded = seg
            for bname, rhs in bindings.items():
                if re.search(rf"\b{re.escape(bname)}\b", seg):
                    expanded += " " + rhs
            decl = Decl(config, lineno, " ".join(expanded.split()))
            decl.applied_all = applied_all
            um = re.match(r"^\w+\s*\(\s*([A-Za-z_]\w*)\s*\)\s*$", seg.strip()) \
                or re.match(r"^\w+\s+([A-Za-z_]\w*)\s*$", seg.strip())
            if um and um.group(1) not in bindings:
                decl.unresolved = True
            # engine reasons: projects, resolved aliases, file/string coords
            coords = []
            for a in decl.aliases:
                key = _norm_key(a.replace(".", "-"))
                hit = catalog.get(key) or catalog.get(_norm_key(a))
                if hit:
                    coords.append((a, hit[0], hit[1], hit[2]))
                    if has_engine_token(f"{hit[0]}:{hit[1]}") or \
                            has_engine_token(a.replace(".", "-")):
                        decl.engine_reasons.append(
                            f"engine artifact libs.{a} -> "
                            f"{hit[0]}:{hit[1]}")
                    if is_google_group(hit[0]) or \
                            has_google_push_token(f"{hit[0]}:{hit[1]}") or \
                            has_google_push_token(a.replace(".", "-")):
                        decl.google_reasons.append(
                            f"Google artifact libs.{a} -> "
                            f"{hit[0]}:{hit[1]}")
                else:
                    if has_engine_token(a.replace(".", "-")):
                        decl.engine_reasons.append(
                            f"engine artifact alias libs.{a} (unresolved)")
                    if has_google_push_token(a.replace(".", "-")):
                        decl.google_reasons.append(
                            f"Google artifact alias libs.{a} (unresolved)")
            decl.triple = "; ".join(
                f"libs.{a} -> {g}:{n}" for a, g, n, _ln in coords)
            for p in decl.projects:
                if is_engine_module(p):
                    decl.engine_reasons.append(f"engine project {p}")
                if is_google_push_module(p):
                    decl.google_reasons.append(f"Google push project {p}")
            for f in decl.files:
                if has_engine_token(f):
                    decl.engine_reasons.append(f"engine file {f!r}")
                if has_google_push_token(f):
                    decl.google_reasons.append(f"Google push file {f!r}")
            for st in decl.strings:
                if ":" in st and has_engine_token(st) and \
                        st not in decl.projects:
                    decl.engine_reasons.append(
                        f"engine coordinate {st!r}")
                if ":" in st and \
                        (is_google_group(st.split(":")[0]) or
                         has_google_push_token(st)) and \
                        st not in decl.projects:
                    decl.google_reasons.append(f"Google coordinate {st!r}")
            decls.append(decl)
            idx += 1
    return decls


# --------------------------------------------------------------------------
# engine
# --------------------------------------------------------------------------

def module_dir(root, module):
    if module in (":", ""):
        return root
    return root.joinpath(*[p for p in module.split(":") if p])


def find_build(root, module):
    d = module_dir(root, module)
    for name in ("build.gradle.kts", "build.gradle"):
        p = d / name
        if p.is_file():
            return p
    return None


def check_tree(root, bases):
    root = Path(root)
    result = {"violations": [], "notes": [], "errors": [],
              "modules": [], "records": {}, "closure": [],
              "root_name": None, "google_owners": {}}
    if not root.is_dir():
        result["errors"].append(f"root not a directory: {root}")
        return result
    settings_p = root / "settings.gradle.kts"
    catalog_p = root / "gradle" / "libs.versions.toml"
    if not settings_p.is_file():
        result["errors"].append(f"missing {settings_p}")
        return result
    if not catalog_p.is_file():
        result["errors"].append(f"missing {catalog_p}")
        return result
    settings_text = strip_comments(settings_p.read_text(errors="replace"))
    modules, root_name = parse_settings(settings_text)
    result["root_name"] = root_name
    catalog = parse_catalog(catalog_p)
    gated = gated_modules(settings_text)

    all_modules = []
    if find_build(root, ":"):
        all_modules.append(":")
    for mod in modules:
        if mod not in all_modules:
            all_modules.append(mod)
    result["modules"] = all_modules
    module_set = set(modules) | {":"}

    for mod in all_modules:
        bf = find_build(root, mod)
        if bf is None:
            result["records"][mod] = (None, [])
            continue
        rel = bf.relative_to(root).as_posix()
        result["records"][mod] = (rel, parse_build_file(bf, catalog))

    # Push-module isolation (#19 slice 4): only :app may depend on the
    # Android push adapter module :feature-push-android. Any other module
    # (notably :data) wiring it -- in any configuration, guarded or not --
    # couples core data paths to the Android adapter and FAILS. Root
    # subprojects{}/allprojects{} declarations apply it to every module and
    # FAIL the same way. :feature-push-android's own dependencies stay owned
    # by scripts/check_push_android.py (exact project set [':feature-push']),
    # so this rule owns the dependents, not the module itself.
    PUSH_ANDROID = ":feature-push-android"
    for mod in all_modules:
        if mod == ":app" or mod == PUSH_ANDROID:
            continue
        rel, decls = result["records"].get(mod, (None, []))
        for d in decls:
            if PUSH_ANDROID not in d.projects:
                continue
            if mod == ":" and not d.applied_all:
                continue  # plain root dependencies{} stays a NOTE elsewhere
            where = f"{rel}:{d.line}" if rel else f"{mod} (no build file)"
            label = ("applies to every module (root subprojects/allprojects)"
                     if d.applied_all else f"config {d.config}")
            result["violations"].append(
                f"VIOLATION {mod} {label}: project {PUSH_ANDROID} declared "
                f"outside :app -- only the app may wire the Android push "
                f"adapter [{where}] (#19 slice 4 push isolation)")

    # Fail-closed scans for constructs this lexical parser cannot follow:
    # a settings projectDir remap or an applied local script can point a
    # module at declarations the checker never reads. Never a fake pass.
    if re.search(r"\.projectDir\s*=", settings_text):
        result["errors"].append(
            "settings.gradle.kts: projectDir remap present; module "
            "directories cannot be determined lexically (not inspected)")
    for mod in all_modules:
        rel0, _decls0 = result["records"].get(mod, (None, []))
        if not rel0:
            continue
        body = strip_comments((root / rel0).read_text(errors="replace"))
        if re.search(r"apply\s*\(\s*from\s*=", body) or \
                re.search(r"apply\s+from\s*:", body):
            result["errors"].append(
                f"{rel0}: apply(from ...) local script present; its "
                f"declarations are not inspected")

    for base in bases:
        if base not in module_set:
            result["errors"].append(
                f"base module {base} not included in settings.gradle.kts")
        elif result["records"].get(base, (None,))[0] is None:
            result["errors"].append(
                f"base module {base} has no build.gradle.kts")

    # informational notes: linphone repo / shellOnly conditional / catalog
    for no, line in enumerate(settings_text.splitlines(), 1):
        if "linphone" in line.lower():
            result["notes"].append(
                f"settings.gradle.kts:{no}: linphone repository declared "
                f"(repository alone pulls nothing; a base-closure "
                f"declaration resolving through it would violate)")
            break
    for no, line in enumerate(settings_text.splitlines(), 1):
        if "shellonly" in line.lower():
            result["notes"].append(
                f"settings.gradle.kts:{no}: module inclusion is conditional "
                f"on shellOnly (checker lists all included modules; it does "
                f"not evaluate Gradle properties)")
            break
    for key, (g, n, ln) in sorted(catalog.items()):
        if has_engine_token(f"{g}:{n}") or has_engine_token(key):
            result["notes"].append(
                f"gradle/libs.versions.toml:{ln}: engine catalog entry "
                f"{key} = {g}:{n} (not a violation unless a base-closure "
                f"module declares it)")

    # BFS the base closure through shipping project() deps.
    # (mod, line) of Google declarations already reported here, so the
    # confinement section does not report the same declaration twice.
    google_violated = set()
    closure, parent, queue = [], {}, [b for b in bases if b in module_set]
    seen = set(queue)
    chains = {b: b for b in queue}
    while queue:
        mod = queue.pop(0)
        closure.append(mod)
        rel, decls = result["records"].get(mod, (None, []))
        for d in decls:
            ships, label = classify_config(d.config)
            reasons = list(d.engine_reasons)
            if not gated.get(mod):
                # A module included only under a Gradle-property guard is
                # not part of the default build; its Google deps are judged
                # by the confinement rule below instead.
                reasons += d.google_reasons
            if ships:
                for f in d.files:
                    if f.lower().endswith(".aar"):
                        reasons.append(f"opaque .aar carrier {f!r}")
                for p in d.projects:
                    if is_engine_module(p):
                        continue  # already an engine reason
                    if p not in module_set:
                        reasons.append(
                            f"unknown project {p} (not in "
                            f"settings.gradle.kts; cannot verify clean)")
            where = f"{rel}:{d.line}" if rel else f"{mod} (no build file)"
            if ships and d.unresolved:
                result["errors"].append(
                    f"{where}: unresolved bare-identifier dependency "
                    f"argument in shipping configuration {d.config}; "
                    f"cannot verify clean: {d.text}")
            if reasons:
                entry = (f"VIOLATION {mod} {d.config}: {d.text} "
                         f"[{where}; {label}; base chain: "
                         f"{chains.get(mod, mod)}] -- "
                         + "; ".join(sorted(set(reasons))))
                if ships:
                    result["violations"].append(entry)
                    if d.google_reasons and not gated.get(mod):
                        google_violated.add((mod, d.line))
                else:
                    result["notes"].append(
                        f"{mod} {d.config} [{where}; {label}]: engine/google "
                        f"ref not in a shipping configuration: {d.text}")
            if ships:
                for p in d.projects:
                    if is_engine_module(p) or p not in module_set:
                        continue
                    if result["records"].get(p, (None,))[0] is None:
                        result["errors"].append(
                            f"project {p} in base closure has no build file")
                        continue
                    if p not in seen:
                        seen.add(p)
                        parent[p] = (mod, d)
                        chains[p] = f"{chains.get(mod, mod)} -> {p}"
                        queue.append(p)
    result["closure"] = closure

    # Google (FCM) confinement: the free/default build must contain zero
    # com.google.firebase / com.google.android.gms artifacts. Every Google
    # declaration must live in a module whose settings include is guarded by
    # a Gradle property, and every project dependency reaching that module
    # must sit inside a guard of one of those properties: either guard alone
    # keeps the artifact out of a build that does not set the property.
    google_owners = {}
    google_unguarded = set()  # (mod, line) already VIOLATION-reported unguarded
    for mod in all_modules:
        rel, decls = result["records"].get(mod, (None, []))
        for d in decls:
            if not d.google_reasons:
                continue
            if d.applied_all:
                continue  # root subprojects/allprojects loop reports it once
            ships, label = classify_config(d.config)
            where = f"{rel}:{d.line}" if rel else f"{mod} (no build file)"
            reasons = "; ".join(sorted(set(d.google_reasons)))
            if not ships:
                result["notes"].append(
                    f"{mod} {d.config} [{where}; {label}]: Google artifact "
                    f"not in a shipping configuration: {d.text} ({reasons})")
                continue
            # Opt-in guards, two levels: the module's settings include
            # (B's rule) or the declaration itself (a project dependency
            # declared inside `if (googlePush) { ... }`). Either keeps the
            # artifact out of a build that does not set the property.
            module_props = gated.get(mod) or {}
            opt_in = {p for p, present in module_props.items() if present}
            decl_guard = enclosing_props(
                strip_comments((root / rel).read_text(errors="replace")),
                d.line) if rel else {}
            decl_opt_in = {p for p, present in decl_guard.items() if present}
            required = opt_in or decl_opt_in
            if not required:
                if (mod, d.line) in google_violated:
                    continue  # already reported by the base-closure walk
                # No :app carve-out (iceman check on #670): an UNGUARDED
                # Google declaration in :app would land in the default
                # build, so it is a violation here. Guarded :app Google
                # decls fall through to the confined NOTE below, matching
                # the outside-base-closure informational treatment.
                result["violations"].append(
                    f"VIOLATION {mod} {d.config}: Google artifact in a "
                    f"module not gated by a Gradle property that opts it in "
                    f"(the default build would contain it): {d.text} "
                    f"[{where}; {label}] -- {reasons}")
                google_unguarded.add((mod, d.line))
                continue
            if opt_in:
                # Only module-gated owners are tracked: every project
                # dependency that reaches them must be guarded too.
                google_owners.setdefault(mod, set()).update(required)
                confinement = ("confined to a module included only with "
                               + gated_label(module_props))
            else:
                confinement = ("confined by a declaration guard: "
                               + gated_label(decl_guard))
            result["notes"].append(
                f"{mod} {d.config} [{where}; {label}]: Google artifact "
                + confinement + f": {d.text} ({reasons})")
    owner_mods = dict(google_owners)
    for mod in all_modules:
        if mod in owner_mods or not is_google_push_module(mod):
            continue
        props = {p for p, present in (gated.get(mod) or {}).items() if present}
        owner_mods[mod] = props
    for mod in sorted(owner_mods):
        props = owner_mods[mod]
        for src in all_modules:
            if src == mod:
                continue
            rel, decls = result["records"].get(src, (None, []))
            for d in decls:
                if mod not in d.projects:
                    continue
                if d.applied_all:
                    continue  # root subprojects/allprojects loop reports it
                ships, label = classify_config(d.config)
                if not ships:
                    continue
                guard = enclosing_props(
                    strip_comments((root / rel).read_text(errors="replace")),
                    d.line) if rel else {}
                if (src, d.line) in google_violated:
                    continue  # base-closure walk already reported this decl
                # any(): one opt-in property on the declaration is enough.
                # With conjunctive gating (A and B) a dep guarded by only A
                # is accepted; when A is set but B is not, Gradle fails on
                # the missing project instead of silently adding Google.
                if not any(guard.get(prop) is True for prop in props):
                    props_label = ("a -P" + "/".join(sorted(props)) + " guard"
                                   if props else "any guard")
                    result["violations"].append(
                        f"VIOLATION {src} {d.config}: project {mod} "
                        f"(Google push) declared outside {props_label}; the "
                        f"default "
                        f"build would reach Google artifacts: {d.text} "
                        f"[{rel}:{d.line}; {label}; guard properties: "
                        f"{gated_label(guard) or 'none'}]")
    result["google_owners"] = google_owners

    # #708 F-Droid/Google combo guard: whenever :feature-push-google is
    # included, settings must reject Google ON together with
    # fdroidWithoutAmr=true before configuring. A missing, weakened
    # condition or a lost rejection message lets an F-Droid build bundle
    # Firebase/GMS, so any of them is a VIOLATION here.
    if ":feature-push-google" in modules:
        combo_ok = False
        m = re.search(
            r'if\s*\(\s*googlePush\s*&&\s*providers\.gradleProperty\('
            r'"fdroidWithoutAmr"\)\.orNull\s*==\s*"true"\s*\)',
            settings_text)
        if m:
            i = settings_text.find("{", m.end())
            if i >= 0:
                depth, j = 0, i
                while j < len(settings_text):
                    if settings_text[j] == "{":
                        depth += 1
                    elif settings_text[j] == "}":
                        depth -= 1
                        if depth == 0:
                            break
                    j += 1
                body = settings_text[i:j]
                combo_ok = (
                    re.search(r"throw\s+org\.gradle\.api\.GradleException\s*\(",
                              body) is not None
                    and "incompatible with -PfdroidWithoutAmr=true" in body)
        if not combo_ok:
            result["violations"].append(
                "VIOLATION settings.gradle.kts: F-Droid/Google combo guard "
                "(googlePush ON + fdroidWithoutAmr=true) missing, weakened "
                "or not throwing (#708): F-Droid builds must not bundle "
                "Firebase/GMS")

    # #834 ML Kit combo guards: settings.gradle.kts must reject -PmlkitEngine
    # together with -PengineFree and with -PfdroidWithoutAmr=true (F-Droid
    # forbids Google ML Kit). Brace-scoped extraction keeps the googlePush
    # throw above from satisfying these checks, and the check only runs while
    # the feature is referenced (settings text or any app declaration), so a
    # catalog-only orphan still fails closed.
    app_build_trigger_path = root / "app/build.gradle.kts"
    app_build_trigger = (
        app_build_trigger_path.read_text(errors="replace")
        if app_build_trigger_path.is_file() else ""
    )
    if "mlkit" in settings_text.lower() or "mlkit" in app_build_trigger.lower():
        mlkit_pairs = (
            (
                r'if\s*\(\s*mlkitEngine\s*&&\s*providers\.gradleProperty\("engineFree"\)\.isPresent\s*\)',
                "-PmlkitEngine is incompatible with -PengineFree",
            ),
            (
                r'if\s*\(\s*mlkitEngine\s*&&\s*providers\.gradleProperty\("fdroidWithoutAmr"\)\.orNull\s*==\s*"true"\s*\)',
                "-PmlkitEngine is incompatible with -PfdroidWithoutAmr=true",
            ),
        )
        for pattern, needle in mlkit_pairs:
            combo_ok = False
            m = re.search(pattern, settings_text)
            if m:
                i = settings_text.find("{", m.end())
                if i >= 0:
                    depth, j = 0, i
                    while j < len(settings_text):
                        if settings_text[j] == "{":
                            depth += 1
                        elif settings_text[j] == "}":
                            depth -= 1
                            if depth == 0:
                                break
                        j += 1
                    body = settings_text[i:j]
                    combo_ok = (
                        re.search(r"throw\s+org\.gradle\.api\.GradleException\s*\(", body)
                        is not None
                        and needle in body
                    )
            if not combo_ok:
                result["violations"].append(
                    f"VIOLATION settings.gradle.kts: ML Kit combo guard ({needle}) "
                    "missing, weakened or not throwing (#834): F-Droid/engineFree "
                    "builds must not bundle Google ML Kit"
                )

    # #834 K11: Moonshine confinement combo guards. The review showed no
    # guard script mentioned Moonshine at all, so moving the AAR out of its
    # guard stayed green everywhere. Mirror the ML Kit block: the exact
    # condition text plus a throw inside its braces, so a flipped or weakened
    # condition is a VIOLATION. (Both guards live in app/build.gradle.kts.)
    if "moonshine" in settings_text.lower() or "moonshine" in app_build_trigger.lower():
        moonshine_pairs = (
            (
                r'if\s*\(\s*moonshineEngine\s*&&\s*engineFree\s*\)',
                "-PmoonshineEngine is incompatible with -PengineFree",
            ),
            (
                r'if\s*\(\s*moonshineEngine\s*&&\s*fdroidWithoutAmr\s*\)',
                "-PmoonshineEngine is incompatible with -PfdroidWithoutAmr=true",
            ),
        )
        for pattern, needle in moonshine_pairs:
            combo_ok = False
            m = re.search(pattern, app_build_trigger)
            if m:
                i = app_build_trigger.find("{", m.end())
                if i >= 0:
                    depth, j = 0, i
                    while j < len(app_build_trigger):
                        if app_build_trigger[j] == "{":
                            depth += 1
                        elif app_build_trigger[j] == "}":
                            depth -= 1
                            if depth == 0:
                                break
                        j += 1
                    body = app_build_trigger[i:j]
                    combo_ok = (
                        re.search(r"throw\s+org\.gradle\.api\.GradleException\s*\(", body)
                        is not None
                        and needle in body
                    )
            if not combo_ok:
                result["violations"].append(
                    f"VIOLATION app/build.gradle.kts: Moonshine combo guard ({needle}) "
                    "missing, weakened or not throwing (#834): F-Droid builds must "
                    "not bundle the Moonshine AAR"
                )

    # #834 NPU captions combo guard: -PnpuCaptions must be rejected together
    # with engineFree / F-Droid / Moonshine (the Qualcomm runtime files and the
    # pinned sherpa AAR never enter those builds). Same brace-scoped shape as
    # the Moonshine block above; the check runs while the switch is referenced.
    if "npucaptions" in app_build_trigger.lower():
        npu_pairs = (
            (
                r'if\s*\(\s*nemotronNpu\s*&&\s*\(\s*engineFree\s*\|\|\s*fdroidWithoutAmr\s*\|\|\s*moonshineEngine\s*\)',
                "-PnpuCaptions is incompatible with -PengineFree",
            ),
        )
        for pattern, needle in npu_pairs:
            combo_ok = False
            m = re.search(pattern, app_build_trigger)
            if m:
                i = app_build_trigger.find("{", m.end())
                if i >= 0:
                    depth, j = 0, i
                    while j < len(app_build_trigger):
                        if app_build_trigger[j] == "{":
                            depth += 1
                        elif app_build_trigger[j] == "}":
                            depth -= 1
                            if depth == 0:
                                break
                        j += 1
                    body = app_build_trigger[i:j]
                    combo_ok = (
                        re.search(r"throw\s+org\.gradle\.api\.GradleException\s*\(", body)
                        is not None
                        and needle in body
                    )
            if not combo_ok:
                result["violations"].append(
                    f"VIOLATION app/build.gradle.kts: NPU captions combo guard ({needle}) "
                    "missing, weakened or not throwing (#834): engine-free/F-Droid/Moonshine "
                    "builds must not bundle the Qualcomm runtime files"
                )

    # Root subprojects{}/allprojects{} declarations apply to every
    # module, the base included: shipping ones with engine/unknown
    # payloads are violations, not root-only notes.
    root_rel, root_decls = result["records"].get(":", (None, []))
    for d in root_decls:
        if not d.applied_all:
            continue
        ships, label = classify_config(d.config)
        if not ships:
            continue
        reasons = list(d.engine_reasons)
        # Root subprojects/allprojects applies to every module including the
        # base, so a Google artifact there is never gated out: violation.
        reasons += d.google_reasons
        for f in d.files:
            if f.lower().endswith(".aar"):
                reasons.append(f"opaque .aar carrier {f!r}")
        for p in d.projects:
            if is_engine_module(p):
                continue  # already an engine reason
            if p not in module_set:
                reasons.append(
                    f"unknown project {p} (not in "
                    f"settings.gradle.kts; cannot verify clean)")
        if reasons:
            if (":", d.line) in google_violated:
                continue  # base-closure walk already reported this decl
            result["violations"].append(
                f"VIOLATION : {d.config}: {d.text} "
                f"[{root_rel}:{d.line}; {label}; applied via root "
                f"subprojects/allprojects to base closure] -- "
                + "; ".join(sorted(set(reasons))))

    closure_set = set(closure)
    for mod in all_modules:
        if mod in closure_set:
            continue
        rel, decls = result["records"].get(mod, (None, []))
        for d in decls:
            if (mod, d.line) in google_unguarded:
                continue  # unguarded Google decl already VIOLATION-reported
            if d.engine_reasons or d.google_reasons:
                ships, label = classify_config(d.config)
                result["notes"].append(
                    f"{mod} (outside base closure) {d.config} "
                    f"[{rel}:{d.line}; {label}]: engine/google dep in "
                    f"non-base module (informational): {d.text} "
                    f"({'; '.join(sorted(set(d.engine_reasons + d.google_reasons)))})")
    return result


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("root", nargs="?", default=".",
                    help="checkout root (default '.')")
    ap.add_argument("--base", action="append", default=None,
                    help="base module, repeatable (default :shell)")
    a = ap.parse_args(argv)
    bases = a.base or list(DEFAULT_BASES)
    bases = [b if b.startswith(":") else ":" + b for b in bases]
    res = check_tree(Path(a.root), bases)

    print(f"dep-guard: root={a.root}")
    print(f"dep-guard: base module(s): {', '.join(bases)}"
          + ("" if a.base else " (default; see docstring designation)"))
    if res["root_name"]:
        print(f"dep-guard: rootProject.name={res['root_name']}")
    print(f"dep-guard: modules (settings.gradle.kts): "
          f"{', '.join(res['modules']) or '(none)'}")
    if res["google_owners"]:
        print("dep-guard: Google (FCM) artifacts confined to: "
              + ", ".join(
                  f"{m} (only with {gated_label(ps)})"
                  for m, ps in sorted(res["google_owners"].items())))
    else:
        print("dep-guard: Google (FCM) artifacts: none declared")
    print("dep-guard: declared dependencies by module:")
    for mod in res["modules"]:
        rel, decls = res["records"].get(mod, (None, []))
        label = mod if mod != ":" else ": (root)"
        print(f"  {label} ({rel or 'no build file'})"
              f"{' [base closure]' if mod in res['closure'] else ''}")
        if not decls:
            print("    (no dependency declarations)")
        for d in decls:
            ships, clabel = classify_config(d.config)
            extra = f" -> {d.triple}" if d.triple else ""
            eng = " [engine]" if d.engine_reasons else ""
            gtag = " [google-push]" if d.google_reasons else ""
            print(f"    {d.config}: {d.text}{extra} "
                  f"[{rel}:{d.line}] ({clabel}){eng}{gtag}")
    for note in res["notes"]:
        print(f"NOTE {note}")
    for v in res["violations"]:
        print(v)
    for e in res["errors"]:
        print(f"dep-guard: ERROR {e}", file=sys.stderr)
    if res["violations"]:
        print(f"dep-guard: FAIL {len(res['violations'])} violation(s) "
              f"(base closure: {', '.join(res['closure'])})")
        return 1
    if res["errors"]:
        print(f"dep-guard: ERROR {len(res['errors'])} input problem(s)")
        return 2
    print(f"dep-guard: PASS 0 violations "
          f"(base closure: {', '.join(res['closure'])}; "
          f"modules checked: {len(res['modules'])})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
