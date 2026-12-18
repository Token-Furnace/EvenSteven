#!/usr/bin/env python3
"""Boundary check for :data (#15 first slice).

:data is a plain JVM library holding Android-free call-history publication
policy (HistorySnapshot). It may depend only on :core-model types and its
own package, never on Android/AndroidX, a SIP SDK or app-layer packages.
Android/SQLite adapters stay in :app, which depends on :data.

Checks:
  1. source purity: no import android./androidx./org.linphone., app R,
     @StringRes, or app-layer (sip/telecom/service/ui/...) references in
     data/src/main/kotlin/**/*.kt
  2. build shape: java-library + kotlin.jvm, no com.android/compose/
     linphone/.aar, and the only project dependency is :core-model
  3. wiring: settings.gradle.kts includes :data; app/build.gradle.kts
     depends on it
  4. anti-resurrection: HistorySnapshot is declared in :data and its file
     and test are gone from the app sources

Usage: python3 scripts/check_data_module.py [ROOT]
Exit: 0 = PASS, 1 = VIOLATION(s).
"""

import argparse
import re
import sys
from pathlib import Path

DATA = Path("data")
SRC = DATA / "src/main/kotlin"
BUILD = DATA / "build.gradle.kts"
APP_DATA = Path("app/src/main/java/org/evensteven/phone/data")
APP_DATA_TEST = Path("app/src/test/java/org/evensteven/phone/data")
HISTORY_SNAPSHOT = SRC / "org/evensteven/phone/data/HistorySnapshot.kt"

APP_LAYER = re.compile(
    r"org\.evensteven\.phone\.(sip|telecom|service|routing|messaging|ui|push|network)\b"
)
BUILD_FORBIDDEN = ("com.android", "compose", "linphone", ".aar")
PROJECT_RE = re.compile(r"""project\(\s*["']([^"']+)["']\s*\)""")


def problems(root):
    """Return a list of :data boundary violations for the tree at root."""
    root = Path(root)
    out = []

    files = sorted((root / SRC).rglob("*.kt")) if (root / SRC).is_dir() else []
    if not files:
        out.append(f"missing sources under {SRC}")
    for path in files:
        rel = path.relative_to(root)
        text = path.read_text(encoding="utf-8", errors="replace")
        for n, line in enumerate(text.splitlines(), 1):
            if re.match(r"^import\s+android\.", line):
                out.append(f"{rel}:{n}: Android import")
            if re.match(r"^import\s+androidx\.", line):
                out.append(f"{rel}:{n}: AndroidX import")
            if re.match(r"^import\s+org\.linphone\.", line):
                out.append(f"{rel}:{n}: Linphone import")
            if "org.evensteven.phone.R" in line:
                out.append(f"{rel}:{n}: app R reference")
            if "@StringRes" in line:
                out.append(f"{rel}:{n}: @StringRes")
            if "R.string" in line:
                out.append(f"{rel}:{n}: R.string")
        m = APP_LAYER.search(text)
        if m:
            out.append(f"{rel}: app-layer reference {m.group(0)!r}")

    history = root / HISTORY_SNAPSHOT
    if not history.is_file():
        out.append(f"missing {HISTORY_SNAPSHOT}")
    elif not re.search(r"(?m)^class HistorySnapshot\b", history.read_text(encoding="utf-8", errors="replace")):
        out.append(":data no longer declares HistorySnapshot")

    build_path = root / BUILD
    if not build_path.is_file():
        out.append(f"missing {BUILD}")
    else:
        build = build_path.read_text(encoding="utf-8")
        if "java-library" not in build:
            out.append("data build missing java-library")
        if "kotlin.jvm" not in build:
            out.append("data build missing kotlin.jvm")
        for bad in BUILD_FORBIDDEN:
            if bad in build:
                out.append(f"data build contains forbidden {bad!r}")
        for dep in PROJECT_RE.findall(build):
            if dep != ":core-model":
                out.append(f"data build depends on forbidden project {dep!r}")
        if 'project(":core-model")' not in build:
            out.append("data build does not depend on :core-model")

    settings = root / "settings.gradle.kts"
    if not settings.is_file() or '":data"' not in settings.read_text(encoding="utf-8"):
        out.append("settings.gradle.kts does not include :data")
    app_build = root / "app/build.gradle.kts"
    if not app_build.is_file() or 'project(":data")' not in app_build.read_text(encoding="utf-8"):
        out.append("app/build.gradle.kts does not depend on :data")

    if (root / APP_DATA / "HistorySnapshot.kt").exists():
        out.append(f"moved file still in app: {APP_DATA / 'HistorySnapshot.kt'}")
    if (root / APP_DATA_TEST / "HistorySnapshotTest.kt").exists():
        out.append(f"moved test still in app: {APP_DATA_TEST / 'HistorySnapshotTest.kt'}")

    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("root", nargs="?", default=".", help="repository root")
    args = ap.parse_args(argv)
    found = problems(Path(args.root))
    for p in found:
        print("VIOLATION " + p)
    print(f"data-module-boundary: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
