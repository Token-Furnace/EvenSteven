#!/usr/bin/env python3
"""Shell boundary check (production inputs only). No fixture mode.

Usage:
  python3 scripts/check_shell.py --deps DEPS --manifest MERGED [--apk APK] [--aab AAB]

Checks (fail = exit 1, one VIOLATION line each):
  deps:     releaseRuntimeClasspath tree has no project :app/:feature*,
            no linphone/gms/firebase/zxing coordinate, no *.aar carrier.
  manifest: package org.evensteven.phone; zero permissions except the
            matching signature self-permission; zero uses-feature/queries;
            exactly one activity (MAIN/LAUNCHER); no other components
            (AndroidX ProfileInstallReceiver tolerated).
  apk/aab:  only libandroidx.graphics.path.so natives; assets limited to
            dexopt baseline profiles; DEX has no forbidden descriptors
            or RoleManager; services files name no forbidden class.
Stdlib only. Tradeoffs: deps/blob scanning is lexical (no Gradle/DEX parse);
see REPORT. Exit 2 = input missing/unreadable (never a fake pass).
"""

import argparse
import re
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

PKG = "org.evensteven.phone"
SELF = PKG + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
A = "{http://schemas.android.com/apk/res/android}"
BAD_DEPS = (
    "org.linphone",
    "com.google.android.gms",
    "com.google.firebase",
    "com.google.zxing",
    "project :app",
    "project :feature",
)
BAD_DESCRIPTORS = (
    "Lorg/linphone/",
    "Lorg/evensteven/feature/",
    "Lorg/evensteven/phone/sip/",
    "Lorg/evensteven/phone/telecom/",
    "Lorg/evensteven/phone/push/",
    "Lorg/evensteven/phone/service/",
    "Lorg/evensteven/phone/network/",
    "Lorg/evensteven/phone/messaging/",
    "Lorg/evensteven/phone/routing/",
    "Lorg/evensteven/phone/data/",
    "Lorg/evensteven/phone/ui/MainActivity",
    "Lorg/evensteven/phone/ui/CallIntentActivity",
    "Lorg/evensteven/phone/ui/incall/",
    "Lorg/evensteven/phone/ui/contacts/",
    "Lorg/evensteven/phone/ui/dialpad/",
    "Lorg/evensteven/phone/ui/messages/",
    "Lorg/evensteven/phone/ui/settings/",
    "Lorg/evensteven/phone/ui/components/",
    "Lorg/evensteven/phone/EvenStevenApp",
    "Lorg/evensteven/phone/BuildConfig;",
    "Lorg/evensteven/tsbridge/",
    "Lcom/google/android/gms/",
    "Lcom/google/firebase/",
    "Lcom/google/zxing/",
    "Landroid/app/role/RoleManager",
)
KEEP_SO = {"libandroidx.graphics.path.so"}
KEEP_RECEIVER = "androidx.profileinstaller.ProfileInstallReceiver"


def tag(e):
    return e.tag.rsplit("}", 1)[-1]


def nm(e):
    return e.get(f"{A}name", "")


def check_deps(path, bad):
    report = path.read_text(errors="replace")
    # Gradle 8.14 prints "> Configure project :x" log lines on stdout before the
    # dependency tree (Gradle 8.11 did not). They are build log, not
    # dependencies: keep only the report lines so the project set below is the
    # real graph.
    tree = "\n".join(
        line
        for line in report.splitlines()
        if not line.startswith("> Configure project ")
    )
    projects = set(re.findall(r"project (:[\w:-]+)", tree))
    if projects != {":shell-ui", ":shell-settings", ":core-model"} or "FAILED" in tree:
        bad.append(
            f"Unexpected or unresolved shell dependency graph: {sorted(projects)}"
        )
    for n, line in enumerate(tree.splitlines(), 1):
        for tok in BAD_DEPS:
            if tok in line:
                bad.append(f"deps {path}:{n}: forbidden {tok!r}: {line.strip()}")
        if ".aar" in line.lower() and "project" not in line:
            bad.append(f"deps {path}:{n}: opaque .aar carrier: {line.strip()}")


def check_manifest(path, bad):
    try:
        root = ET.parse(path).getroot()
    except Exception as e:
        bad.append(f"manifest {path}: unreadable: {e}")
        return
    if root.get("package") != PKG:
        bad.append(f"manifest {path}: package={root.get('package')!r} expected {PKG!r}")
    declared = {
        nm(e): e.get(f"{A}protectionLevel", "")
        for e in root.iter()
        if tag(e) == "permission"
    }
    launchers = []
    for e in root.iter():
        t, name = tag(e), nm(e)
        if t == "permission":
            if name != SELF or declared.get(name) != "signature":
                bad.append(
                    f"manifest {path}: permission {name} level={declared.get(name)!r}"
                )
        elif t.startswith("uses-permission"):
            if name != SELF or declared.get(SELF) != "signature":
                bad.append(f"manifest {path}: uses-permission {name}")
        elif t == "uses-feature":
            bad.append(f"manifest {path}: uses-feature {name}")
        elif t == "queries":
            bad.append(f"manifest {path}: <queries> forbidden")
        elif t == "receiver" and name == KEEP_RECEIVER:
            pass
        elif t in ("service", "receiver", "provider", "activity-alias"):
            bad.append(f"manifest {path}: forbidden <{t} {name}>")
        elif t == "activity":
            acts = [nm(x) for x in e.iter() if tag(x) == "action"]
            cats = [nm(x) for x in e.iter() if tag(x) == "category"]
            if (
                name == "org.evensteven.shell.MainActivity"
                and acts == ["android.intent.action.MAIN"]
                and cats == ["android.intent.category.LAUNCHER"]
            ):
                launchers.append(name)
            else:
                bad.append(f"manifest {path}: activity {name} acts={acts} cats={cats}")
    if len(launchers) != 1:
        bad.append(f"manifest {path}: expected 1 launcher, found {launchers}")


def check_artifact(path, bad):
    try:
        z = zipfile.ZipFile(path)
    except Exception as e:
        bad.append(f"artifact {path}: unreadable zip: {e}")
        return
    with z:
        if not any(n in z.namelist() for n in ("classes.dex", "base/dex/classes.dex")):
            bad.append(f"artifact {path}: missing classes.dex")
        for info in z.infolist():
            n, low, base = (
                info.filename,
                info.filename.lower(),
                info.filename.rsplit("/", 1)[-1],
            )
            if low.endswith(".so") and base not in KEEP_SO:
                bad.append(f"artifact {path}: native payload {n}")
            is_asset = "/assets/" in low or low.startswith("assets/")
            if is_asset and low not in (
                "assets/dexopt/baseline.prof",
                "assets/dexopt/baseline.profm",
            ):
                bad.append(f"artifact {path}: asset payload {n}")
            if n.endswith(".dex"):
                data = z.read(info)
                for d in BAD_DESCRIPTORS:
                    if d.encode() in data:
                        bad.append(f"artifact {path}:{n}: forbidden descriptor {d}")
            if "/META-INF/services/" in n or n.startswith("META-INF/services/"):
                for line in z.read(info).decode("utf-8", "replace").splitlines():
                    s = line.strip().replace(".", "/")
                    if any(
                        b.removeprefix("L").rstrip(";") in s for b in BAD_DESCRIPTORS
                    ):
                        bad.append(
                            f"artifact {path}:{n}: forbidden provider {line.strip()}"
                        )


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--deps", required=True, help="releaseRuntimeClasspath report")
    ap.add_argument("--manifest", required=True, help="merged release manifest")
    ap.add_argument("--apk", default=None, help="optional .apk smoke check")
    ap.add_argument("--aab", default=None, help="optional .aab smoke check")
    a = ap.parse_args()
    for f in (a.deps, a.manifest, a.apk, a.aab):
        if f and not Path(f).is_file():
            print(f"shell-boundary: missing input {f}", file=sys.stderr)
            return 2
    bad = []
    check_deps(Path(a.deps), bad)
    check_manifest(Path(a.manifest), bad)
    if a.apk:
        check_artifact(Path(a.apk), bad)
    if a.aab:
        check_artifact(Path(a.aab), bad)
    for v in bad:
        print("VIOLATION " + v)
    print(f"shell-boundary: {len(bad)} violation(s)")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
