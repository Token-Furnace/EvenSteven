#!/usr/bin/env python3
"""Packaged-artifact check for the engine-free build variant (issue #25).

scripts/check_engine_free.py is the lexical boundary guard for -PengineFree:
it proves the settings/module wiring BEFORE Gradle runs. This checker opens
the BUILT APK and proves no engine payload was packaged anyway (transitive
AAR, stale build output, an engine module sneaking back in through a
conditional that flipped). Checker-only wiring: it never runs Gradle.

Guard families (parity with scripts/check_engine_free.py docstring):
  1. native engine payloads under lib/<abi>/ must be absent:
     liblinphone*, libbaresip*, libmoonshine*, libonnxruntime* (case-
     insensitive on the library name: AGP stores names as built and a
     repackaged case variant must still fail closed). moonshine ships
     libmoonshine.so + libmoonshine-jni.so, both caught by the prefix.
     #834: the NPU captions payload joins the families - libqnn* (the four
     Qualcomm runtime libraries) and libsherpa* (the sherpa engine), refused
     with -PengineFree at configuration time and proven absent here.
  2. ServiceLoader registrations naming the Linphone engine must be absent.
     Rule kept simple, fail-closed: any entry under META-INF/services whose
     path contains "linphone" (any case), or whose content contains
     "org.linphone", fails. Justification: the Linphone SDK's own provider
     registrations travel under org.linphone.* service paths and FQCNs, so
     path OR content covers the SDK leak either way; a path naming Linphone
     in any case trips because zip entry names are case-preserving and the
     provider FQCN capitalizes Linphone. The EvenSteven module provider
     (org.evensteven.phone.sip.LinphoneSipEngineFactoryProvider, registered
     module-side in :engine-linphone) is deliberately NOT in this floor: its
     module is settings-guarded, scripts/check_engine_free.py check 4 pins the
     registration roots, and a packaged provider without its SDK payload
     still trips family 1 (liblinphone*.so) - keeping the floor narrow avoids
     false positives on legit EvenSteven service files (baresip provider,
     smsRoleProof providers) that an engine-free build may legitimately keep.
  3. libmsamr.so must NOT fail by default: -PengineFree does not drop the AMR
     codec (codec-less base is a separate owner decision, -PfdroidWithoutAmr).
     No msamr rule exists in this checker, so an AMR payload passes silently.
  4. --forbid-gojni additionally fails on lib/*/libgojni.so: absent-mode
     (post-#23) engine-free APKs carry no gojni. OFF by default because @main
     engineFree APKs legitimately contain the bundled bridge gojni
     (tailscale-bridge.aar still ships in every build).

Usage:
  python3 scripts/check_engine_free_apk.py [--forbid-gojni] APK...

Exit: 0 clean, 1 VIOLATION line(s), 2 usage / unreadable input (never a fake
pass: a missing file or a non-zip APK is an error, not a pass).
"""

import argparse
import sys
import zipfile
from pathlib import Path

# lib/<abi>/<basename>.so payload families an engine-free APK must never carry.
# #834: the NPU captions payload (Qualcomm runtime + sherpa engine) is refused
# with -PengineFree at configuration time; these prefixes prove it was not
# packaged anyway.
ENGINE_SO_PREFIXES = (
    "liblinphone", "libbaresip", "libmoonshine", "libonnxruntime",
    "libqnn", "libsherpa",
)
# Absent-mode (post-#23) additionally forbids the bundled bridge gojni.
FORBIDDEN_GOJNI = "libgojni.so"

SERVICES_PREFIX = "META-INF/services/"
SERVICES_PATH_TOKEN = "linphone"
SERVICES_CONTENT_TOKEN = "org.linphone"

CHECKER = "engine-free-apk"


class InputError(Exception):
    """APK missing/unreadable/not a zip; maps to exit code 2."""


def _lib_basename(entry_name):
    """lib/<abi>/<basename>.so -> lowercased basename, else None."""
    parts = entry_name.split("/")
    if len(parts) != 3 or parts[0] != "lib":
        return None
    return parts[2].lower()


def check_apk(path, forbid_gojni=False):
    """Return the violation lines for one APK; raise InputError on bad input."""
    path = Path(path)
    if not path.exists():
        raise InputError(f"APK not found: {path}")
    if not path.is_file():
        raise InputError(f"APK is not a regular file: {path}")
    try:
        archive = zipfile.ZipFile(path)
    except (zipfile.BadZipFile, OSError) as exc:
        raise InputError(f"not a readable zip/APK: {path}: {exc}") from exc

    violations = []
    try:
        with archive:
            for info in archive.infolist():
                if info.is_dir():
                    continue
                name = info.filename
                base = _lib_basename(name)
                if base is not None and base.endswith(".so"):
                    if forbid_gojni and base == FORBIDDEN_GOJNI.lower():
                        violations.append(
                            f"{path}: packaged absent-mode gojni payload {name}"
                        )
                        continue
                    if any(base.startswith(p.lower()) for p in ENGINE_SO_PREFIXES):
                        violations.append(
                            f"{path}: packaged engine payload {name}"
                        )
                        continue
                low = name.lower()
                if low.startswith(SERVICES_PREFIX.lower()):
                    if SERVICES_PATH_TOKEN in low:
                        violations.append(
                            f"{path}: linphone service registration {name}"
                        )
                        continue
                    try:
                        data = archive.read(info)
                    except (OSError, zipfile.BadZipFile) as exc:
                        raise InputError(
                            f"unreadable entry {name} in {path}: {exc}"
                        ) from exc
                    if SERVICES_CONTENT_TOKEN.encode() in data:
                        violations.append(
                            f"{path}: linphone service registration {name} "
                            "(org.linphone content)"
                        )
    except InputError:
        raise
    except (OSError, zipfile.BadZipFile) as exc:
        raise InputError(f"unreadable archive entry in {path}: {exc}") from exc
    return violations


def main(argv=None):
    parser = argparse.ArgumentParser(
        description=__doc__.splitlines()[0], allow_abbrev=False
    )
    parser.add_argument(
        "--forbid-gojni", action="store_true",
        help="also fail on lib/*/libgojni.so (absent-mode, post-#23; OFF by "
             "default because @main engineFree APKs ship the bundled bridge gojni)",
    )
    parser.add_argument("apks", nargs="+", type=Path, help="built APK(s) to inspect")
    args = parser.parse_args(argv)

    violations = errors = 0
    for apk in args.apks:
        try:
            found = check_apk(apk, forbid_gojni=args.forbid_gojni)
        except InputError as exc:
            errors += 1
            print(f"{CHECKER}: ERROR {exc}", file=sys.stderr)
            continue
        for line in found:
            violations += 1
            print(f"VIOLATION {line}")
    if violations:
        print(f"{CHECKER}: FAIL {violations} engine payload violation(s)")
        return 1
    if errors:
        print(f"{CHECKER}: ERROR {errors} input problem(s)")
        return 2
    print(f"{CHECKER}: PASS 0 engine payload violations")
    return 0


if __name__ == "__main__":
    sys.exit(main())
