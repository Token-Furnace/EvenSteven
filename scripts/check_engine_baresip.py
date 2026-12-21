#!/usr/bin/env python3
"""Boundary check for :engine-baresip (#21 slices 1-2).

The baresip native port interface is a plain JVM module: it must never
see Android, a SIP SDK, native loading, or app-layer packages. Slice 1
moved the port seam; slice 2 (#418) moved BaresipSipEngine into this
module against the :sip-api contract and :core-model types.

Checks:
  1. source purity: no android./androidx. imports, no app-layer imports
     (telecom/service/data/ui/push/network/messaging) in
     engine-baresip/src/main/kotlin/**/*.kt; :core-model imports allowed
  2. engine/native absence: no org.linphone, LinphoneEngine, com.tutpro
     tokens and no loadLibrary/System.loadLibrary native loading
  3. build shape: java-library + kotlin.jvm, no com.android/compose/
     linphone/.aar; permitted project dependencies are :core-model,
     :sip-api and :core-routing (ALLOWED_PROJECTS below)
  4. wiring: settings.gradle.kts includes :engine-baresip;
     app/build.gradle.kts depends on it
  5. anti-resurrection: interface BaresipNativePort is declared in
     :engine-baresip and nowhere in app's sip/baresip package

Usage: python3 scripts/check_engine_baresip.py [--root ROOT]
Exit: 0 = PASS, 1 = VIOLATION(s).
"""

import argparse
import re
import sys
from pathlib import Path

MODULE = Path("engine-baresip")
SRC = MODULE / "src/main/kotlin"
BUILD = MODULE / "build.gradle.kts"
APP_PORT_DIR = Path("app/src/main/java/org/evensteven/phone/sip/baresip")

# "LinphoneEngine" deliberately not a token: engine KDoc legitimately
# references the other engine in comments; SDK dependence is banned via
# the org.linphone token + import purity below.
# "System.load(" (paren directly after load) must not match System.loadLibrary(.
FORBIDDEN_TOKENS = ("org.linphone", "com.tutpro", "loadLibrary", "System.load(")
APP_LAYER_IMPORT = re.compile(
    r"^\s*import\s+org\.evensteven\.phone\.(telecom|service|data|ui|push|network|messaging)\b",
    re.M,
)
ALLOWED_PROJECTS = {
    'project(":core-model")',
    'project(":sip-api")',
    'project(":core-routing")',
}
DECL = re.compile(r"(?m)^interface BaresipNativePort\b")
ENGINE_DECL = re.compile(r"(?m)^class BaresipSipEngine\b")


def source_files(root):
    return sorted((Path(root) / SRC).rglob("*.kt"))


def problems(root):
    """Return a list of boundary violations for the tree at root."""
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
            if re.match(r"^\s*import\s+android\.", line):
                out.append(f"{rel}:{n}: Android import")
            if re.match(r"^\s*import\s+androidx\.", line):
                out.append(f"{rel}:{n}: AndroidX import")
            if "org.evensteven.phone.R" in line:
                out.append(f"{rel}:{n}: app R reference")
            if "@StringRes" in line or "R.string" in line:
                out.append(f"{rel}:{n}: @StringRes/R.string reference")
        for token in FORBIDDEN_TOKENS:
            if token in text:
                out.append(f"{rel}: engine/native reference {token!r}")
        m = APP_LAYER_IMPORT.search(text)
        if m:
            out.append(f"{rel}: app-layer import {m.group(0)!r}")

    cpp_dir = root / MODULE / "src/main/cpp"
    if cpp_dir.is_dir():
        for path in sorted(cpp_dir.rglob("*")):
            if not path.is_file() or path.suffix not in (".c", ".h"):
                continue
            ctext = path.read_text(encoding="utf-8", errors="replace")
            crel = path.relative_to(root)
            for n, line in enumerate(ctext.splitlines(), 1):
                for token in ("org.linphone", "com.tutpro"):
                    if token in line:
                        out.append(f"{crel}:{n}: engine/native reference {token!r}")

    build_path = root / BUILD
    if not build_path.is_file():
        out.append(f"missing {BUILD}")
    else:
        build = build_path.read_text(encoding="utf-8", errors="replace")
        if "java-library" not in build:
            out.append("engine-baresip build missing java-library")
        if "kotlin.jvm" not in build:
            out.append("engine-baresip build missing kotlin.jvm")
        for bad in ("com.android", "compose", "linphone", ".aar"):
            if bad in build:
                out.append(f"engine-baresip build contains forbidden {bad!r}")
        for dsl in ("externalNativeBuild", "ndkBuild", "prefab"):
            if dsl in build:
                out.append(f"engine-baresip build declares native DSL {dsl!r}")
        for dep in re.findall(r'project\("[^"]+"\)', build):
            if dep not in ALLOWED_PROJECTS:
                out.append(f"engine-baresip build project dependency not whitelisted: {dep}")

    settings = root / "settings.gradle.kts"
    if not settings.is_file() or '":engine-baresip"' not in settings.read_text(encoding="utf-8", errors="replace"):
        out.append("settings.gradle.kts does not include :engine-baresip")
    app_build = root / "app/build.gradle.kts"
    if not app_build.is_file() or 'project(":engine-baresip")' not in app_build.read_text(encoding="utf-8", errors="replace"):
        out.append("app/build.gradle.kts does not depend on :engine-baresip")

    core_text = "\n".join(texts)
    if not DECL.search(core_text):
        out.append("engine-baresip no longer declares interface BaresipNativePort")
    if not ENGINE_DECL.search(core_text):
        out.append("engine-baresip no longer declares class BaresipSipEngine")
    app_dir = root / APP_PORT_DIR
    if app_dir.is_dir():
        app_text = "\n".join(
            p.read_text(encoding="utf-8", errors="replace")
            for p in sorted(app_dir.rglob("*.kt"))
        )
        if DECL.search(app_text):
            out.append("moved type still declared in app: BaresipNativePort")
        if ENGINE_DECL.search(app_text):
            out.append("moved type still declared in app: BaresipSipEngine")

    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--root", default=".", help="repository root")
    args = ap.parse_args(argv)
    found = problems(Path(args.root))
    for p in found:
        print("VIOLATION " + p)
    print(f"engine-baresip-boundary: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
