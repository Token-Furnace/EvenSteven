#!/usr/bin/env python3
"""Release-artifact guard: no remote-control or opt-in VVM contents (#489, #1471).

Remote control is a lab-only testing feature (docs/REMOTE-CONTROL.md):
the real implementation lives in :app's remoteControlOn source set and the
:feature-remotecontrol module, which switch-off builds (the default,
including every release/Play build) never put on their runtime classpath. This checker proves a built artifact stayed clean by
scanning it for the identifiers below - class descriptors and method names
in DEX, resource names/values in the resource table, and string constants
anywhere else in the archive.

The token list below is the single place that defines "any remote-control
class or string" for this guard. It is deliberately specific (our class
names and identifiers, not the bare words "remote"/"control"): the shared
local event model in org.evensteven.events (logcat/caption diagnostics) is
release code and is not listed, and third-party libraries may legitimately
mention remote playback etc.

Scope: every APK/AAB zip entry. Native libraries (*.so) are scanned for
NATIVE_TOKENS only: Go keeps function and source file names in the binary,
so the tailnet listener (tailscale-bridge/remote_control_listener.go, build
tag "remotecontrol") shows up in the lab bridge and must not in a switch-off build.

Positive control: this checker must FAIL on a switch-on APK/AAB (built
with -PremoteControl=true, which contains the real classes). CI runs both
directions: every release artifact must pass, the switch-on build must fail.

Usage: python3 scripts/check_no_remote_control.py [--no-visual-voicemail] ARTIFACT...
Exit: 0 = clean, 1 = selected feature token found, 2 = input error
(never a fake pass: an artifact with no DEX to scan is an error).
"""

import argparse
import sys
import zipfile
from pathlib import Path

# --- The class/string list (single source of truth for this guard) --------
# Class descriptors / type names (dex and jar class entries).
CLASS_TOKENS = (
    "org/evensteven/phone/remote/",
    "org/evensteven/remotecontrol/",
    "org/evensteven/phone/appseam/AppSeamRemoteControl",
    "org/evensteven/phone/ui/seam/RemoteControl",
    "RemoteControlAppServer",
    "RemoteControlSessionManager",
    "RemoteControlKeyStore",
    "RemoteControlKeyLoader",
    "RemoteControlIntegration",
    "RemoteControlIndicatorBanner",
    "RemoteControlRegistry",
    "RemoteControlDispatchContext",
    "RemoteControlStubHandler",
    "RemoteControlHandledLedgerStore",
    "RegisterRemoteControlHost",
    "RemoteControlEnvelopeGuard",
    "RemoteControlLoopbackServer",
    "RemoteControlPipeline",
    "RemoteControlTransport",
    "RemoteControlAuditRingBuffer",
    "RemoteControlSessionIndicatorState",
    "RemoteControlIndicatorReducer",
    "RemoteControlActionPlanner",
    "RemoteControlFrameCodec",
    "RemoteControlRateLimiter",
    "RemoteControlTsnetAclPolicy",
    "RemoteControlKeyAllowlistCodec",
    "Ed25519SignatureVerifier",
    "PureEd25519Verifier",
    "RemoteControlSignatureVerifier",
    "HandledCommandStore",
    "SeenScreenSnapshot",
    "SeenScreenJsonModel",
    "RemoteControlKillSwitch",
    "RemoteControlSessionSeam",
)

# Method names and string constants (dex string pool, resource table).
STRING_TOKENS = (
    "ensureRemoteControlRelay",
    "stopRemoteControlRelay",
    "remote_control_",
    "remote_control_enabled",
    "remote_control_indicator",
    "route_err_remote_emergency",
    "remote-control",
    "authorized_keys.json",
)

# Go function and source file names (native libraries).
NATIVE_TOKENS = (
    b"RemoteControlRelay",
    b"remote_control_listener",
)

ALL_TOKENS = tuple(t.encode("utf-8") for t in CLASS_TOKENS + STRING_TOKENS)
# VVM is opt-in. Keep its release absence check in this artifact scanner so
# APK and AAB coverage, including fail-closed DEX validation, stays identical.
_VISUAL_VOICEMAIL_TEXT = (
    "org/evensteven/phone/voicemail/",
    "org/evensteven/phone/sms/CarrierDataSmsGate",
    "org/evensteven/voicemail/omtp/",
    "vvm_",
    "CarrierVoicemailService",
    "CarrierDataTextReceiver",
    "VoicemailSyncJob",
    ".voicemail.VoicemailActivity",
    "android.telephony.VisualVoicemailService",
    "android.telephony.VisualVoicemailSms",
    "android.permission.BIND_VISUAL_VOICEMAIL_SERVICE",
    "android.permission.CHANGE_NETWORK_STATE",
    "com.samsung.vvm",
    "com.samsung.vvm.se",
)
VISUAL_VOICEMAIL_TOKENS = tuple(
    (text, text.encode(encoding))
    for text in _VISUAL_VOICEMAIL_TEXT
    for encoding in ("utf-8", "utf-16-le", "utf-16-be")
)
# --- End of token list ------------------------------------------------------

_DEX_SUFFIX = ".dex"


class InputError(Exception):
    """Artifact missing/unreadable/unverifiable; maps to exit code 2."""


def _is_dex(name):
    low = name.lower()
    if not low.endswith(_DEX_SUFFIX):
        return False
    base = low.rsplit("/", 1)[-1]
    return base == "classes.dex" or (
        base.startswith("classes") and base[7:-4].isdigit()
    )


def check(path, no_visual_voicemail=False):
    """Scan one artifact. Returns a list of violation strings (empty = clean).

    Raises InputError when the artifact is missing, unreadable, not a zip,
    or carries no DEX entry to verify.
    """
    path = Path(path)
    if not path.exists():
        raise InputError(f"artifact not found: {path}")
    if not path.is_file():
        raise InputError(f"artifact is not a regular file: {path}")
    try:
        archive = zipfile.ZipFile(path)
    except (zipfile.BadZipFile, OSError) as exc:
        raise InputError(f"not a readable zip/archive: {path}: {exc}") from exc

    category = "visual-voicemail" if no_visual_voicemail else "remote-control"
    tokens_to_scan = VISUAL_VOICEMAIL_TOKENS if no_visual_voicemail else ALL_TOKENS
    violations = []
    dex_entries = 0
    try:
        with archive:
            for info in archive.infolist():
                name = info.filename
                if name.lower().endswith(".so"):
                    tokens = [(token.decode("utf-8"), token) for token in NATIVE_TOKENS] \
                        if not no_visual_voicemail else []
                elif no_visual_voicemail:
                    tokens = VISUAL_VOICEMAIL_TOKENS
                else:
                    tokens = [(token.decode("utf-8"), token) for token in tokens_to_scan]
                if _is_dex(name):
                    dex_entries += 1
                try:
                    data = archive.read(info)
                except (OSError, zipfile.BadZipFile) as exc:
                    raise InputError(
                        f"unreadable archive entry {name} in {path}: {exc}") from exc
                for token_text, token in tokens:
                    if token in data:
                        violations.append(
                            f"{path}: entry {name} contains {category} "
                            f"token {token_text!r}")
                        break  # one hit per entry is enough evidence
    except InputError:
        raise
    except (OSError, zipfile.BadZipFile) as exc:
        raise InputError(f"unreadable archive {path}: {exc}") from exc

    if dex_entries == 0:
        raise InputError(
            f"no DEX entries found (cannot verify class absence): {path}")
    return violations


def main(argv=None):
    parser = argparse.ArgumentParser(
        description=__doc__.splitlines()[0], allow_abbrev=False)
    parser.add_argument("artifacts", nargs="+", type=Path,
                        help="built release APK/AAB to inspect")
    parser.add_argument("--no-visual-voicemail", action="store_true",
                        help="reject visual-voicemail classes, resources, components, and permissions")
    args = parser.parse_args(argv)

    label = "no-visual-voicemail" if args.no_visual_voicemail else "no-remote-control"

    violations = errors = 0
    for artifact in args.artifacts:
        try:
            found = check(artifact, no_visual_voicemail=args.no_visual_voicemail)
        except InputError as exc:
            errors += 1
            print(f"{label}: ERROR {exc}", file=sys.stderr)
            continue
        if found:
            violations += len(found)
            for violation in found:
                print(f"VIOLATION {violation}")
        else:
            print(f"{label}: artifact={artifact} clean")
    if violations:
        print(f"{label}: FAIL {violations} violation(s)")
        return 1
    if errors:
        print(f"{label}: ERROR {errors} input problem(s)")
        return 2
    if args.no_visual_voicemail:
        print("no-visual-voicemail: PASS (no visual voicemail classes, resources, components, or permissions found)")
    else:
        print("no-remote-control: PASS (no remote-control class or string found)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
