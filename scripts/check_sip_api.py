#!/usr/bin/env python3
"""Boundary check for :sip-api (#16 slice 1).

The module is a plain JVM library holding engine-agnostic SIP contracts
(engine selection/choice/lifecycle + signaling descriptor today; the SipEngine interface joins
once its parameter types have moved to :core-model). It must never see
Android/AndroidX, the app's R class, SIP engine implementations or
app-layer packages. This is the lexical counterpart of the compile-time
boundary (android.jar and the engine SDKs are not on the classpath).

Checks:
  1. source purity: no ^import android./androidx., org.evensteven.phone.R,
     @StringRes or R.string in sip-api/src/main/kotlin/**/*.kt
  2. engine absence: no org.linphone, LinphoneEngine, BaresipEngine or
     com.tutpro tokens. Bare lowercase `linphone`/`baresip` are NOT
     forbidden: SipEngineKind names and its derived log token are data
     in this module, not dependencies.
  3. app-layer absence: no import of org.evensteven.phone.{telecom,
     service,data,routing,messaging,ui,push,network}. Imports of the
     module's own org.evensteven.phone.sip package and of
     org.evensteven.phone.model (:core-model) are allowed.
  4. build shape: java-library + kotlin.jvm, no com.android, compose,
     linphone or .aar; the only permitted project dependency is
     project(":core-model").
  5. wiring: settings.gradle.kts includes :sip-api (inside the
     shellOnly guard, so the shell graph is unchanged);
     app/build.gradle.kts depends on it.
  6. anti-resurrection: the moved contract types are declared in
     sip-api and nowhere in app's sip package.

Usage: python3 scripts/check_sip_api.py [--root ROOT]
Exit: 0 = PASS, 1 = VIOLATION(s).
"""

import argparse
import re
import sys
from pathlib import Path

MODULE = Path("sip-api")
SRC = MODULE / "src/main/kotlin"
BUILD = MODULE / "build.gradle.kts"
APP_SIP = Path("app/src/main/java/org/evensteven/phone/sip")

# Types moved from app's sip package into :sip-api (slice 1, #16;
# AudioDeviceKind added by #22 retarget - engine-agnostic vocabulary).
MOVED_TYPES = (
    "SipEngineKind",
    "SelectionUnavailableReason",
    "Selection",
    "EngineSelection",
    "EngineChoiceParser",
    "EngineLifecycleState",
    "EngineLifecycleOp",
    "EngineLifecycle",
    "SignalingProxySpec",
    "SignalingRouteInput",
    "SignalingRoute",
    "AudioDeviceKind",
    "IncomingAccountSnapshot",
    "VoipEngineListener",
    "SipEngine",
    "EngineBinding",
    "Socks5Codec",
    "Socks5Handshake",
    "Socks5Target",
    "Socks5Credentials",
    "DtmfPolicy",
    "DtmfHoldGuard",
    "EncryptionGuard",
    "MediaRelayGuard",
    "RelayTerminationPolicy",
    "EncryptionConfirmationPolicy",
    "DeferredEncryptionTermination",
    "IncomingAccountBinder",
    "SipAudioDevicePolicy",
)

ENGINE_TOKENS = ("org.linphone", "LinphoneEngine", "BaresipEngine", "com.tutpro")
APP_LAYER_IMPORT = re.compile(
    r"^import\s+org\.evensteven\.phone\.(telecom|service|data|routing|messaging|ui|push|network)\b",
    re.M,
)
ALLOWED_PROJECT = 'project(":core-model")'


def source_files(root):
    return sorted((Path(root) / SRC).rglob("*.kt"))


def problems(root):
    """Return a list of boundary violations for the tree at root."""
    root = Path(root)
    out = []

    files = source_files(root)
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
            if "org.evensteven.phone.R" in line:
                out.append(f"{rel}:{n}: app R reference")
            if "@StringRes" in line:
                out.append(f"{rel}:{n}: @StringRes")
            if "R.string" in line:
                out.append(f"{rel}:{n}: R.string")
        for token in ENGINE_TOKENS:
            if token in text:
                out.append(f"{rel}: engine reference {token!r}")
        m = APP_LAYER_IMPORT.search(text)
        if m:
            out.append(f"{rel}: app-layer import {m.group(0)!r}")

    build_path = root / BUILD
    if not build_path.is_file():
        out.append(f"missing {BUILD}")
    else:
        build = build_path.read_text(encoding="utf-8")
        if "java-library" not in build:
            out.append("sip-api build missing java-library")
        if "kotlin.jvm" not in build:
            out.append("sip-api build missing kotlin.jvm")
        for bad in ("com.android", "compose", "linphone", ".aar"):
            if bad in build:
                out.append(f"sip-api build contains forbidden {bad!r}")
        for dep in re.findall(r'project\("[^"]+"\)', build):
            if dep != ALLOWED_PROJECT:
                out.append(f"sip-api build project dependency not whitelisted: {dep}")

    settings = root / "settings.gradle.kts"
    if not settings.is_file() or '":sip-api"' not in settings.read_text(encoding="utf-8"):
        out.append("settings.gradle.kts does not include :sip-api")
    app_build = root / "app/build.gradle.kts"
    if not app_build.is_file() or 'project(":sip-api")' not in app_build.read_text(encoding="utf-8"):
        out.append("app/build.gradle.kts does not depend on :sip-api")

    core_text = "\n".join(
        p.read_text(encoding="utf-8", errors="replace") for p in files
    )
    app_sip_dir = root / APP_SIP
    app_text = (
        "\n".join(
            p.read_text(encoding="utf-8", errors="replace")
            for p in sorted(app_sip_dir.rglob("*.kt"))
        )
        if app_sip_dir.is_dir()
        else ""
    )
    for name in MOVED_TYPES:
        decl = rf"(?m)^(?:enum class|sealed class|data class|interface|class|object) {name}\b"
        if not re.search(decl, core_text):
            out.append(f"sip-api no longer declares {name}")
        if re.search(decl, app_text):
            out.append(f"moved type still declared in app: {name}")

    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--root", default=".", help="repository root")
    args = ap.parse_args(argv)
    found = problems(Path(args.root))
    for p in found:
        print("VIOLATION " + p)
    print(f"sip-api-boundary: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
