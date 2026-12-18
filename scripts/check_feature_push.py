#!/usr/bin/env python3
"""Boundary check for :feature-push (#19 slice).

Web Push crypto is a plain JVM module: JDK crypto only, never Android,
org.json, a SIP engine or app-layer packages. Registration, receivers and
credential storage stay in `:app` (Android adapters over protected
storage); this slice moves only the crypto leaf.

Checks:
  1. source purity: no forbidden imports (android.*, androidx.*,
     org.json.*, org.linphone.*, app-layer sip/telecom/service/data/ui/
     network/messaging/routing) in feature-push/src/main/kotlin/**/*.kt
  2. build shape: java-library + kotlin.jvm, no project dependencies at
     all, no com.android/compose/linphone/.aar
  3. wiring: settings.gradle.kts includes :feature-push;
     app/build.gradle.kts depends on it
  4. anti-resurrection: WebPushCrypto.kt is gone from app's push package
     and `object WebPushCrypto` is declared in :feature-push

Usage: python3 scripts/check_feature_push.py [ROOT]
Exit: 0 = PASS, 1 = VIOLATION(s).
"""

import argparse
import re
import sys
from pathlib import Path

CORE = Path("feature-push")
SRC = CORE / "src/main/kotlin"
BUILD = CORE / "build.gradle.kts"
APP_PUSH = Path("app/src/main/java/org/evensteven/phone/push")
MOVED_FILES = ("WebPushCrypto.kt",)
MOVED_DECLS = ("object WebPushCrypto",)
FORBIDDEN_IMPORT_PREFIXES = (
    "android.",
    "androidx.",
    "org.json.",
    "org.linphone.",
    "org.evensteven.phone.sip.",
    "org.evensteven.phone.telecom.",
    "org.evensteven.phone.service.",
    "org.evensteven.phone.data.",
    "org.evensteven.phone.ui.",
    "org.evensteven.phone.network.",
    "org.evensteven.phone.messaging.",
    "org.evensteven.phone.routing.",
)
IMPORT = re.compile(r"^\s*import\s+([\w.]+(?:\.\*)?)\s*(?:as\s+\w+)?\s*(?://.*)?$")


def source_files(root):
    return sorted((Path(root) / SRC).rglob("*.kt"))


def problems(root):
    """Return a list of boundary violations for the tree at root."""
    root = Path(root)
    out = []

    files = source_files(root)
    if not files:
        out.append(f"missing sources under {SRC}")
    texts = {}
    for path in files:
        rel = path.relative_to(root)
        text = path.read_text(encoding="utf-8", errors="replace")
        texts[rel] = text
        for n, line in enumerate(text.splitlines(), 1):
            m = IMPORT.match(line)
            if not m:
                continue
            name = m.group(1)
            for prefix in FORBIDDEN_IMPORT_PREFIXES:
                if name == prefix.rstrip(".") or name.startswith(prefix):
                    out.append(
                        f"{rel}:{n}: forbidden import {name!r} "
                        f"({prefix}* is outside the :feature-push boundary)"
                    )
                    break

    build_path = root / BUILD
    if not build_path.is_file():
        out.append(f"missing build file {BUILD}")
    else:
        build = build_path.read_text(encoding="utf-8", errors="replace")
        if "`java-library`" not in build or "kotlin.jvm" not in build:
            out.append(f"{BUILD}: build shape must be java-library + kotlin.jvm")
        for token in ("com.android", "compose", "linphone", ".aar", "org.json"):
            if token in build:
                out.append(f"{BUILD}: forbidden build token {token!r}")
        if "project(" in build:
            out.append(f"{BUILD}: forbidden project( dependency; :feature-push is a leaf")

    settings = root / "settings.gradle.kts"
    if not settings.is_file() or ":feature-push" not in settings.read_text(encoding="utf-8", errors="replace"):
        out.append("settings.gradle.kts: missing :feature-push include")
    app_build = root / "app/build.gradle.kts"
    if not app_build.is_file() or 'implementation(project(":feature-push"))' not in app_build.read_text(encoding="utf-8", errors="replace"):
        out.append('app/build.gradle.kts: missing implementation(project(":feature-push")) app dependency')

    for name in MOVED_FILES:
        if (root / APP_PUSH / name).is_file():
            out.append(f"{APP_PUSH}/{name}: moved file still in app")
    joined = "\n".join(texts.values())
    for decl in MOVED_DECLS:
        if decl not in joined:
            out.append(f"{SRC}: missing declaration {decl!r}")

    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("root", nargs="?", default=".", metavar="ROOT")
    args = ap.parse_args(argv)
    found = problems(args.root)
    for line in found:
        print(line)
    print(f"feature-push-boundary: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
