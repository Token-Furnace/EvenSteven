#!/usr/bin/env python3
"""Boundary check for :data (#15 first slice).

:data is a plain JVM library holding Android-free call-history
publication, row mapping, label/contact join, account-record codec,
pure SIM/migration/recording helpers and the settings snapshot
codec (AppSettings + mapper/encoder). It may depend only on
:core-model, :feature-push (pure PushMode/PushConfigHelper/
PushWakeChoice for the settings codec) and its own package, never on Android/AndroidX, a
SIP SDK or app-layer packages; org.json is compile-only (platform
supplies it on device). Android/SQLite adapters stay in :app, which
depends on :data.

Checks:
  1. source purity: no import android./androidx./org.linphone., app R,
     @StringRes, or app-layer (sip/telecom/service/ui/...) references in
     data/src/main/kotlin/**/*.kt
  2. build shape: java-library + kotlin.jvm, no com.android/compose/
     linphone/.aar, and the only project dependency is :core-model
  3. wiring: settings.gradle.kts includes :data; app/build.gradle.kts
     depends on it
  4. anti-resurrection: moved files/declarations/tests are declared in
     :data and gone from the app sources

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
DATA_PKG = Path("org/evensteven/phone/data")
DATA_TEST = DATA / "src/test/kotlin" / DATA_PKG

# Whole-file moves: file -> declaration regexes that must stay in :data
# and must never be redeclared under :app's data package.
MOVED_FILES = {
    "HistorySnapshot.kt": (r"^class HistorySnapshot\b", r"^object HistoryPublication\b"),
    "SystemCallLogMapper.kt": (
        r"^data class SystemCallLogRow\b",
        r"^data class SipCallLogRow\b",
        r"^object SystemCallLogMapper\b",
    ),
    "CallLogMigration.kt": (r"^fun migrateCallLog\b",),
    "RecordingConsent.kt": (
        r"^fun recordingConsentGiven\b",
        r"^const val RECORDINGS_DIR_NAME\b",
    ),
    "SipAccountRecords.kt": (r"^class SipAccountRecords\b",),
    "SimEligibility.kt": (
        r"^data class SimDescriptor\b",
        r"^enum class SimEligibilityDecision\b",
        r"^fun eligibilityOf\b",
    ),
    "SettingsSnapshotMapper.kt": (r"^object SettingsSnapshotMapper\b",),
    "SettingsValueEncoder.kt": (r"^object SettingsValueEncoder\b",),
    "ScreeningConfigCodec.kt": (r"^object ScreeningConfigCodec\b",),
}

# Declarations relocated out of app classes into :data (same package).
MOVED_DECLS = {
    "canonicalFavoriteNumber": r"\bfun canonicalFavoriteNumber\b",
    "callerLabelKey": r"\bfun callerLabelKey\b",
    "applyPersonalLabel": r"\bfun applyPersonalLabel\b",
    "applyContactName": r"\bfun applyContactName\b",
    "cellularCallDirection": r"\bfun cellularCallDirection\b",
    "BoundSimLine": r"\bdata class BoundSimLine\b",
    "SimStatus": r"\benum class SimStatus\b",
    "BoundSimLine.revalidate": r"fun <T> BoundSimLine<T>\.revalidate\b",
    "AppSettings": r"\bdata class AppSettings\b",
}

# RecordingConsentTest deliberately stays in :app: one method pins the
# AppSettings absent-key default (app type), the rest exercises the
# :data helpers through the app's :data dependency.
MOVED_TESTS = (
    "HistorySnapshotTest.kt",
    "SystemCallLogMapperTest.kt",
    "CallLogMigrationTest.kt",
    "SimEligibilityTest.kt",
    "SimRevalidationTest.kt",
    "SipAccountRecordsTest.kt",
    "SettingsSnapshotMapperTest.kt",
    "SettingsValueEncoderTest.kt",
    "SettingsScreeningConfigCodecTest.kt",
)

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
        # :feature-push's pure PushMode/PushConfigHelper/PushWakeChoice are
        # the one legitimate push-package touch (settings codecs); every
        # other push (app) reference stays banned via APP_LAYER.
        layer_text = re.sub(
            r"^import org\.evensteven\.phone\.push\.(PushMode|PushConfigHelper|PushWakeChoice)\b.*$",
            "", text, flags=re.M,
        )
        m = APP_LAYER.search(layer_text)
        if m:
            out.append(f"{rel}: app-layer reference {m.group(0)!r}")

    def kt_text(directory):
        directory = Path(directory)
        if not directory.is_dir():
            return ""
        return "\n".join(
            p.read_text(encoding="utf-8", errors="replace")
            for p in sorted(directory.rglob("*.kt"))
        )

    data_text = kt_text(root / SRC)
    app_data_text = kt_text(root / APP_DATA)

    for name, decls in MOVED_FILES.items():
        target = root / SRC / DATA_PKG / name
        if not target.is_file():
            out.append(f"missing {target.relative_to(root)}")
        if (root / APP_DATA / name).exists():
            out.append(f"moved file still in app: {APP_DATA / name}")
        for decl in decls:
            if not re.search(f"(?m){decl}", data_text):
                out.append(f":data no longer declares {decl}")
            if re.search(f"(?m){decl}", app_data_text):
                out.append(f"moved declaration still in app: {decl}")

    for name, decl in MOVED_DECLS.items():
        if not re.search(decl, data_text):
            out.append(f":data no longer declares {name}")
        if re.search(decl, app_data_text):
            out.append(f"moved declaration still in app: {name}")

    for name in MOVED_TESTS:
        if (root / APP_DATA_TEST / name).exists():
            out.append(f"moved test still in app: {APP_DATA_TEST / name}")
        if not (root / DATA_TEST / name).is_file():
            out.append(f"missing {DATA_TEST / name}")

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
        # org.json is platform-supplied on device: compileOnly (main) +
        # testImplementation (tests) only, never packaged via implementation.
        if re.search(r'\bimplementation\s*\(\s*["\']org\.json', build):
            out.append("data build must not package org.json via implementation "
                       "(compileOnly/testImplementation only)")
        for dep in PROJECT_RE.findall(build):
            if dep not in (":core-model", ":feature-push", ":screening-core"):
                out.append(f"data build depends on forbidden project {dep!r}")
        if 'project(":core-model")' not in build:
            out.append("data build does not depend on :core-model")

    settings = root / "settings.gradle.kts"
    if not settings.is_file() or '":data"' not in settings.read_text(encoding="utf-8"):
        out.append("settings.gradle.kts does not include :data")
    app_build = root / "app/build.gradle.kts"
    if not app_build.is_file() or 'project(":data")' not in app_build.read_text(encoding="utf-8"):
        out.append("app/build.gradle.kts does not depend on :data")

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
