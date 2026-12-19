#!/usr/bin/env python3
"""Boundary check for the engine-free build variant (issue #25).

`-PengineFree` must produce an app with NO SIP engine while the default
build stays behavior-identical. This checker is the lexical guard for that
claim; it does not run Gradle.

Checks:
  1. settings.gradle.kts includes :engine-baresip only behind the
     engineFree presence guard.
  2. app/build.gradle.kts publishes BuildConfig ENGINE_FREE, makes the
     Linphone SDK and :engine-baresip dependencies conditional, adds the
     engineFull source root only for engine builds, and registers the
     engineFree manifest overlay.
  3. no org.linphone import (and no :engine-baresip app-layer import)
     remains under app/src/main: adapters live in app/src/engineFull or
     :engine-baresip.
  4. the provider registration exists exactly where ServiceLoader reads it
     (app/src/engineFull/resources/META-INF/services/...), naming both the
     Linphone and the baresip provider exactly once: :engine-baresip stays a
     pure adapter module and cannot construct the app-side Android port, so
     both app-side provider implementations live in engineFull.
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
SERVICE_REL = Path("META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider")
LINPHONE_SERVICE = ENGINE_FULL / "resources" / SERVICE_REL
LINPHONE_PROVIDER = "org.evensteven.phone.sip.LinphoneSipEngineFactoryProvider"
BARESIP_PROVIDER = "org.evensteven.phone.sip.baresip.BaresipSipEngineFactoryProvider"
ENGINE_FREE_MANIFEST = Path("app/src/engineFree/AndroidManifest.xml")
PROGUARD = Path("app/proguard-rules.pro")

LANGUAGE_IMPORT = re.compile(r"(?m)^import\s+org\.linphone\.")
BARESIP_IMPORT = re.compile(r"(?m)^import\s+org\.evensteven\.phone\.sip\.baresip\.")


def _text(root, rel):
    path = Path(root) / rel
    if not path.is_file():
        return None
    return path.read_text(encoding="utf-8", errors="replace")


def _guard_window(text, needle, before=400):
    """True when needle appears within `before` chars after an engineFree mention."""
    index = text.find(needle)
    while index >= 0:
        window = text[max(0, index - before):index]
        if 'gradleProperty("engineFree")' in window or "engineFree" in window:
            return True
        index = text.find(needle, index + 1)
    return False


def problems(root):
    """Return a list of engine-free boundary violations for the tree at root."""
    root = Path(root)
    out = []

    settings = _text(root, SETTINGS)
    if settings is None:
        out.append(f"missing {SETTINGS}")
    else:
        include = 'include(":engine-baresip")'
        if include not in settings:
            out.append("settings.gradle.kts does not include :engine-baresip at all")
        elif not _guard_window(settings, include):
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
        linphone_index = app_build.find("libs.linphone.sdk")
        if linphone_index < 0:
            out.append("app/build.gradle.kts no longer declares libs.linphone.sdk")
        else:
            window = app_build[max(0, linphone_index - 200):linphone_index]
            if "if (!engineFree)" not in window:
                out.append("libs.linphone.sdk is not guarded by if (!engineFree)")
        baresip_index = app_build.find('project(":engine-baresip")')
        if baresip_index < 0:
            out.append('app/build.gradle.kts no longer declares project(":engine-baresip")')
        else:
            window = app_build[max(0, baresip_index - 200):baresip_index]
            if "if (!engineFree)" not in window:
                out.append(":engine-baresip dependency is not guarded by if (!engineFree)")
        if "src/engineFull/java" not in app_build:
            out.append("app/build.gradle.kts does not add src/engineFull/java")
        else:
            src_index = app_build.find("src/engineFull/java")
            window = app_build[max(0, src_index - 400):src_index]
            if "if (!engineFree)" not in window:
                out.append("src/engineFull/java is not guarded by if (!engineFree)")
        if "src/engineFree/AndroidManifest.xml" not in app_build:
            out.append("app/build.gradle.kts does not register the engineFree manifest overlay")
        if "merges +=" not in app_build or str(SERVICE_REL) not in app_build:
            out.append("app/build.gradle.kts does not merge the provider service files")

    main_dir = root / APP_MAIN
    if not main_dir.is_dir():
        out.append(f"missing {APP_MAIN}")
    else:
        for path in sorted(main_dir.rglob("*.kt")):
            text = path.read_text(encoding="utf-8", errors="replace")
            rel = path.relative_to(root)
            if LANGUAGE_IMPORT.search(text):
                out.append(f"{rel}: org.linphone import outside engineFull")
            if BARESIP_IMPORT.search(text):
                out.append(f"{rel}: :engine-baresip import outside engineFull")

    # app/src/test is compiled in BOTH variants: any engine-only import there
    # breaks -PengineFree unit-test compilation (ccpump defect 1 on #549).
    # Engine-dependent tests belong in app/src/engineFullTest.
    test_dir = root / "app/src/test"
    if test_dir.is_dir():
        for path in sorted(test_dir.rglob("*.kt")):
            text = path.read_text(encoding="utf-8", errors="replace")
            rel = path.relative_to(root)
            if LANGUAGE_IMPORT.search(text):
                out.append(f"{rel}: org.linphone import in always-compiled test source")
            if BARESIP_IMPORT.search(text):
                out.append(f"{rel}: :engine-baresip import in always-compiled test source")

    engine_full = root / ENGINE_FULL
    linphone_engine = engine_full / "java/org/evensteven/phone/sip/LinphoneEngine.kt"
    if not linphone_engine.is_file():
        out.append(f"missing {linphone_engine.relative_to(root)}")
    elif not LANGUAGE_IMPORT.search(linphone_engine.read_text(encoding="utf-8", errors="replace")):
        out.append("engineFull LinphoneEngine.kt no longer imports org.linphone")

    service_text = _text(root, LINPHONE_SERVICE)
    if service_text is None:
        out.append(f"missing {LINPHONE_SERVICE}")
    else:
        entries = [
            line.strip()
            for line in service_text.splitlines()
            if line.strip() and not line.strip().startswith("#")
        ]
        for provider in (LINPHONE_PROVIDER, BARESIP_PROVIDER):
            if provider not in entries:
                out.append(f"{LINPHONE_SERVICE} does not register {provider}")
        if len(entries) != 2 or len(set(entries)) != 2:
            out.append(
                f"{LINPHONE_SERVICE} must register exactly the two engine providers, "
                f"found {entries}"
            )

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
