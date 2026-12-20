#!/usr/bin/env python3
"""Boundary check for :feature-push (#19 slices 1-3).

Push crypto, models, wake decision and wire constants are a plain JVM
module: JDK only, never Android, org.json, a SIP engine or app-layer
packages. Registration and credential storage stay in `:app`; the Android
receiver/service adapter lives in `:feature-push-android` (#19 slice 2).

Checks:
  1. source purity: no forbidden imports (android.*, androidx.*,
     org.linphone.*, app-layer sip/telecom/service/data/ui/network/
     messaging/routing) in feature-push/src/main/kotlin/**/*.kt; org.json.*
     is allowed only in the two files that parse ntfy/Web Push payloads
     (DirectNtfyClient.kt, PushSession.kt) and stays compileOnly
  2. build shape: java-library + kotlin.jvm, no project dependencies at
     all, no com.android/compose/linphone/.aar
  3. wiring: settings.gradle.kts includes :feature-push;
     app/build.gradle.kts depends on it
  4. anti-resurrection: moved files are gone from app's push package and
     their declarations exist in :feature-push; the Android adapter file
     UnifiedPushProtocol.kt is gone from app and present in
     :feature-push-android (#19 slice 2)
  5. const delegation: :feature-push-android's UnifiedPushProtocol aliases
     UnifiedPushConstants (single source of wire-constant truth)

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
PUSH_ANDROID = Path("feature-push-android/src/main/java/org/evensteven/phone/push")
APP_PROTOCOL = PUSH_ANDROID / "UnifiedPushProtocol.kt"
MOVED_FILES = ("WebPushCrypto.kt", "PushModels.kt", "PushWakeDecision.kt", "DirectNtfyClient.kt")
MOVED_DECLS = (
    "object WebPushCrypto",
    "enum class PushWakeDecision",
    "object PushConfigHelper",
    "object UnifiedPushConstants",
    "class DirectNtfyClient",
)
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
# org.json comes from the Android framework at runtime and is compileOnly in
# the build; only the payload-parsing files may import it.
JSON_PAYLOAD_FILES = {"DirectNtfyClient.kt", "PushSession.kt"}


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
                if prefix == "org.json." and path.name in JSON_PAYLOAD_FILES:
                    continue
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
        for token in ("com.android", "compose", "linphone", ".aar"):
            if token in build:
                out.append(f"{BUILD}: forbidden build token {token!r}")
        if 'implementation("org.json' in build:
            out.append(f"{BUILD}: org.json must be compileOnly (Android framework provides it at runtime), not implementation")
        if 'compileOnly("org.json' not in build:
            out.append(f"{BUILD}: missing compileOnly org.json for DirectNtfyClient")
        if "project(" in build:
            out.append(f"{BUILD}: forbidden project( dependency; :feature-push is a leaf")

    settings = root / "settings.gradle.kts"
    if not settings.is_file() or 'include(":feature-push")' not in settings.read_text(encoding="utf-8", errors="replace"):
        out.append("settings.gradle.kts: missing :feature-push include")
    app_build = root / "app/build.gradle.kts"
    if not app_build.is_file() or 'implementation(project(":feature-push"))' not in app_build.read_text(encoding="utf-8", errors="replace"):
        out.append('app/build.gradle.kts: missing implementation(project(":feature-push")) app dependency')

    for name in MOVED_FILES:
        if (root / APP_PUSH / name).is_file():
            out.append(f"{APP_PUSH}/{name}: moved file still in app")
    if (root / APP_PUSH / "UnifiedPushProtocol.kt").is_file():
        out.append(f"{APP_PUSH}/UnifiedPushProtocol.kt: moved file still in app (belongs to :feature-push-android)")
    joined = "\n".join(texts.values())
    for decl in MOVED_DECLS:
        if decl not in joined:
            out.append(f"{SRC}: missing declaration {decl!r}")

    protocol_path = root / APP_PROTOCOL
    if not protocol_path.is_file():
        out.append(f"missing {APP_PROTOCOL}")
    elif "UnifiedPushConstants.ACTION_MESSAGE" not in protocol_path.read_text(encoding="utf-8", errors="replace"):
        out.append(f"{APP_PROTOCOL}: const delegation pin missing (UnifiedPushConstants.ACTION_MESSAGE)")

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
