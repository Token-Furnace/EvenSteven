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
     org.evensteven.phone.sip, compileSdk 36, minSdk 26; project dependencies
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
ALLOWED_PROJECTS = {
    'project(":sip-api")',
    'project(":core-model")',
    'project(":core-routing")',
    'project(":feature-api")',
}
DECL = re.compile(r"(?m)^class LinphoneEngine\b")
ENGINE_FREE_ABSENCE = re.compile(r'!providers\.gradleProperty\("engineFree"\)\.isPresent')


def _absence_guarded(text, index, before=400):
    """True when index sits behind an engineFree-ABSENCE guard."""
    window = text[max(0, index - before):index]
    if ENGINE_FREE_ABSENCE.search(window):
        return True
    if "!engineFree" in window and 'gradleProperty("engineFree")' in text:
        return True
    return False


def source_files(root):
    return sorted((Path(root) / SRC).rglob("*.kt"))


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
        if ANDROIDX_TOKEN.search(text):
            out.append(f"{rel}: androidx reference")
        for n, line in enumerate(text.splitlines(), 1):
            stripped = line.strip()
            if stripped.startswith("//"):
                continue
            if COMPOSE_TOKEN.search(line):
                out.append(f"{rel}:{n}: compose reference")
        for token in FORBIDDEN_TOKENS:
            if token in text:
                out.append(f"{rel}: engine/native reference {token!r}")

    tests_dir = root / TESTS
    if tests_dir.is_dir():
        for path in sorted(tests_dir.rglob("*.kt")):
            rel = path.relative_to(root)
            text = path.read_text(encoding="utf-8", errors="replace")
            if "org.linphone" in text:
                out.append(f"{rel}: module test references org.linphone (host-runnable tests must stay SDK-free)")

    build_path = root / BUILD
    if not build_path.is_file():
        out.append(f"missing {BUILD}")
    else:
        build = build_path.read_text(encoding="utf-8", errors="replace")
        if "android.library" not in build:
            out.append("engine-linphone build missing com.android.library")
        if "kotlin.android" not in build:
            out.append("engine-linphone build missing kotlin.android")
        if 'namespace = "org.evensteven.phone.sip"' not in build:
            out.append("engine-linphone build namespace is not org.evensteven.phone.sip")
        if "compileSdk = 36" not in build:
            out.append("engine-linphone build compileSdk is not 36")
        if "minSdk = 26" not in build:
            out.append("engine-linphone build minSdk is not 26")
        if "android.application" in build:
            out.append("engine-linphone build declares com.android.application (must be android-library)")
        for bad in ("compose", ".aar"):
            if bad in build:
                out.append(f"engine-linphone build contains forbidden {bad!r}")
        for dsl in ("jniLibs.srcDir", "externalNativeBuild", "ndkBuild", "prefab"):
            if dsl in build:
                out.append(f"engine-linphone build declares native DSL {dsl!r}")
        for dep in re.findall(r'project\("[^"]+"\)', build):
            if dep not in ALLOWED_PROJECTS:
                out.append(f"engine-linphone build project dependency not whitelisted: {dep}")
        if "libs.linphone.sdk" not in build:
            out.append("engine-linphone build no longer declares libs.linphone.sdk")
        else:
            for exclude in ('exclude(group = "com.google.firebase")',
                             'exclude(group = "com.google.android.gms")'):
                if exclude not in build:
                    out.append(
                        f"engine-linphone build linphone.sdk AAR missing {exclude}"
                    )

    settings = root / "settings.gradle.kts"
    if not settings.is_file():
        out.append("missing settings.gradle.kts")
    else:
        settings_text = settings.read_text(encoding="utf-8", errors="replace")
        needle = 'include(":engine-linphone")'
        index = settings_text.find(needle)
        if index < 0:
            out.append("settings.gradle.kts does not include :engine-linphone at all")
        elif not _absence_guarded(settings_text, index):
            out.append("settings.gradle.kts includes :engine-linphone without the engineFree guard")
    app_build_p = root / "app/build.gradle.kts"
    if not app_build_p.is_file():
        out.append("missing app/build.gradle.kts")
    else:
        app_build = app_build_p.read_text(encoding="utf-8", errors="replace")
        needle = 'project(":engine-linphone")'
        index = app_build.find(needle)
        if index < 0:
            out.append('app/build.gradle.kts no longer declares project(":engine-linphone")')
        else:
            window = app_build[max(0, index - 200):index]
            if "if (!engineFree)" not in window and not ENGINE_FREE_ABSENCE.search(window):
                out.append("app/build.gradle.kts :engine-linphone dependency is not guarded by if (!engineFree)")

    core_text = "\n".join(texts)
    if not DECL.search(core_text):
        out.append("engine-linphone no longer declares class LinphoneEngine")
    app_src = root / "app/src"
    if app_src.is_dir():
        for path in sorted(app_src.rglob("*.kt")):
            text = path.read_text(encoding="utf-8", errors="replace")
            if DECL.search(text):
                out.append(f"moved type still declared in app: LinphoneEngine ({path.relative_to(root)})")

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
