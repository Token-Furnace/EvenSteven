#!/usr/bin/env python3
"""Boundary check for :ui, the reusable main-screen UI module (#20).

:ui owns the pure presentation state, events and navigation extracted from
:app's ui package. Screens that still reach app-only packages stay in :app
until those packages move down (docs/UI-SPLIT.md); this guard pins the
module boundary so a screen slice cannot silently drag app couplings into
:ui ahead of its prerequisite moves.

Checks:
  1. source purity: no import of app-only packages/symbols
     (org.evensteven.phone.{diagnostics,service,remote,ring,sms,i18n},
     org.evensteven.phone.R, org.evensteven.phone.EvenStevenApp,
     org.evensteven.phone.BuildConfig) and no org.evensteven.* import
     outside the allowlist {org.evensteven.phone.model, org.evensteven.phone.ui}
     in ui/src/main/**/*.kt
  2. SIP-SDK absence: no org.linphone/baresip/engine-module import or
     project( in ui/**
  3. build shape: ui/build.gradle.kts declares only project(":core-model")
     among project() deps, no engine artifact
  4. wiring: settings.gradle.kts includes :ui; app/build.gradle.kts
     depends on :ui
  5. anti-resurrection: the moved declarations are absent from
     app/src/main/java/org/evensteven/phone/ui (the app-side ui package)
  6. presence: each moved declaration exists in :ui

Usage: python3 scripts/check_ui_module.py [--root ROOT]
Exit: 0 = PASS, 1 = VIOLATION(s).
"""

import argparse
import re
import sys
from pathlib import Path

UI = Path("ui")
UI_SRC = UI / "src/main/java"
APP_UI = Path("app/src/main/java/org/evensteven/phone/ui")

ALLOWED_ORG = ("org.evensteven.phone.model", "org.evensteven.phone.ui")
FORBIDDEN_APP_ONLY = (
    "org.evensteven.phone.diagnostics",
    "org.evensteven.phone.service",
    "org.evensteven.phone.remote",
    "org.evensteven.phone.ring",
    "org.evensteven.phone.sms",
    "org.evensteven.phone.i18n",
)
FORBIDDEN_SYMBOLS = (
    "org.evensteven.phone.R",
    "org.evensteven.phone.EvenStevenApp",
    "org.evensteven.phone.BuildConfig",
)
ENGINE_MARKERS = ("org.linphone", "baresip", "LinphoneEngine", "BaresipEngine")

MOVED = {
    "MainNavigationState.kt": (
        "MainTab", "RecentsFilter", "PendingLinePick", "MainFabAction",
        "MainNavigationState", "MainNavigationDefaults",
    ),
    "MainIntentRouting.kt": (
        "IncomingIntentEvent", "MainIntentSnapshot", "MainIntentRoute",
        "MainIntentRouter",
    ),
    "MainShellFeatureBoundaries.kt": ("MainShellPlan", "MainShellFeatureBoundaries"),
    "MainPermissionDecisions.kt": ("MainPermissionDecisions",),
    "contacts/ContactActions.kt": (
        "ContactEditAction", "SmsAction", "CopyNumberAction", "FavoriteAction",
        "ContactActionMapping",
    ),
    "contacts/ContactCardPresentation.kt": (
        "ContactEditMode", "ContactLineKind", "ContactLineOption",
        "ContactHistoryEntry", "ContactCardUiState", "ContactHistoryLookup",
        "ContactCardPresentation",
    ),
    "contacts/ContactDirectoryState.kt": ("ContactDirectoryState",),
}

DECL = re.compile(r"(?m)^(?:public |internal |private )?(?:data |enum |sealed )?(?:class|interface|object) (\w+)")


def kt_files(root):
    root = Path(root)
    out = []
    for base in (UI_SRC,):
        d = root / base
        if d.is_dir():
            out += [p for p in d.rglob("*.kt")]
    return out


def problems(root):
    root = Path(root)
    out = []

    # 1+2 source purity and SIP-SDK absence in ui/src/main
    for p in kt_files(root):
        text = p.read_text(encoding="utf-8", errors="replace")
        rel = str(p.relative_to(root))
        for m in re.finditer(r"(?m)^import (.+)$", text):
            imp = m.group(1).rstrip(";").strip()
            base = imp.split(" as ")[0].strip()
            if base.startswith(FORBIDDEN_APP_ONLY):
                out.append(f"{rel}: import of app-only package {base!r}")
            if base in FORBIDDEN_SYMBOLS:
                out.append(f"{rel}: import of app-only symbol {base!r}")
            if base.startswith("org.evensteven.") and not base.startswith(ALLOWED_ORG):
                out.append(f"{rel}: org.evensteven import outside allowlist {base!r}")
            low = base.lower()
            if any(marker.lower() in low for marker in ENGINE_MARKERS):
                out.append(f"{rel}: SIP-SDK/engine import {base!r}")
        if re.search(r"(?m)^import .*linphone", text, re.I) or "baresip" in text.lower():
            if re.search(r"(?m)^import .*(linphone|baresip)", text, re.I):
                out.append(f"{rel}: SIP-SDK import line")
        for marker in ENGINE_MARKERS:
            if re.search(r"(?m)^import .*" + re.escape(marker), text):
                out.append(f"{rel}: SIP-SDK import {marker}")

    # 3 build shape
    build = root / UI / "build.gradle.kts"
    if not build.is_file():
        out.append("missing ui/build.gradle.kts")
    else:
        btext = build.read_text(encoding="utf-8")
        projects = re.findall(r'project\(\s*"([^"]+)"\s*\)', btext)
        for pr in projects:
            if pr != ":core-model":
                out.append(f"ui/build.gradle.kts: project dep outside allowlist {pr}")
        if re.search(r"linphone|baresip", btext, re.I):
            out.append("ui/build.gradle.kts: engine artifact declared")

    # 4 wiring
    settings = root / "settings.gradle.kts"
    stext = settings.read_text(encoding="utf-8") if settings.is_file() else ""
    if not re.search(r'(?m)^[ \t]*include\([^)]*":ui"', stext):
        out.append("settings.gradle.kts: :ui not included")
    appbuild = root / "app/build.gradle.kts"
    atext = appbuild.read_text(encoding="utf-8") if appbuild.is_file() else ""
    if not re.search(r'(?m)^[ \t]*implementation\(project\(":ui"\)\)', atext):
        out.append("app/build.gradle.kts: :ui dependency missing")

    # 5 anti-resurrection in app's ui package
    appui = root / APP_UI
    resurrect = []
    if appui.is_dir():
        for p in appui.rglob("*.kt"):
            text = p.read_text(encoding="utf-8", errors="replace")
            for names in MOVED.values():
                for name in names:
                    if re.search(r"(?m)^(?:public |internal |private )?(?:data |enum |sealed )?(?:class|interface|object) " + re.escape(name) + r"\b", text):
                        resurrect.append(f"{p.relative_to(root)}: moved declaration {name!r} resurrected")
    out += resurrect[:20]

    # 6 presence in :ui
    home = root / UI / "src/main/java/org/evensteven/phone/ui"
    for fname, names in MOVED.items():
        path = home / fname
        if not path.is_file():
            out.append(f"ui/src/main/java/org/evensteven/phone/ui/{fname}: missing home file")
            continue
        text = path.read_text(encoding="utf-8", errors="replace")
        for name in names:
            if not re.search(r"(?m)\b" + re.escape(name) + r"\b", text):
                out.append(f"{fname}: missing declaration {name!r}")
    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--root", default=".", help="repository root")
    args = ap.parse_args(argv)
    found = problems(Path(args.root))
    for p in found:
        print("VIOLATION " + p)
    print(f"ui-module-boundary: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
