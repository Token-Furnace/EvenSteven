#!/usr/bin/env python3
"""Packaged-artifact check for the NPU captions payload (issue #834 release wiring).

scripts/check_npu_captions_apk.py APK --expect on|off proves what the release
APK actually carries, after Gradle ran:

  --expect on   every build except engine-free and F-Droid: the four pinned
                libQnn files and libsherpa-onnx-jni.so are in lib/arm64-v8a
                with the pinned hashes and nowhere else (no other ABI, no
                other zip path), no libmoonshine*, no libonnxruntime*, and
                the licence and notice assets are present.
  --expect off  builds that must never contain the NPU payload (engine-free,
                F-Droid): none of the NPU files anywhere in the APK.

Exit: 0 pass, 1 VIOLATION line(s), 2 usage / unreadable input (never a fake
pass: a missing file or a non-zip APK is an error, not a pass).
"""

import argparse
import hashlib
import sys
import zipfile
from pathlib import Path

CHECKER = "npu-captions-apk"

# The four Qualcomm runtime libraries, pinned (app/build.gradle.kts and
# assets/licenses/qnn-runtime-NOTICE.txt).
LIBQNN_PINS = {
    "libQnnHtp.so": "ebf19c66128da2169176d298b30fcd149d14e2d03f96e629538e26f56b7e2d7d",
    "libQnnSystem.so": "460e782ff0d4de0ff89e1fbf2f4d8a7f96a0b86203d1de0b6db7413d37bc90af",
    "libQnnHtpV79Skel.so": "43c87a5df1e970ba3e518b9ee33962036dd111ac9331dea6be154d8ff460ede8",
    "libQnnHtpV79Stub.so": "21ea3c0d52646332c2312129a90014ed3e6255d198a0109e9c991dd4bacaecf7",
}
SHERPA_LIB = "libsherpa-onnx-jni.so"
# The library inside the sherpa-qnn.aar that app/build.gradle.kts pins
# (sherpaQnnAarSha); Gradle packs it unchanged. A new AAR needs a new value.
SHERPA_PIN = "23f01fe07bf22a64ab97da94b6f4b64d71ccb6dbec93faee1269c01d6059e2f9"
ARM64 = "arm64-v8a"
# Any library of these families is NPU payload, also one nobody pinned.
NPU_PREFIXES = ("libqnn", "libsherpa")
# Payload families an APK must never carry alongside or instead of the NPU
# engine (CPU engines and the CPU ONNX runtime).
FORBIDDEN_PREFIXES = ("libmoonshine", "libonnxruntime")
# Licence and notice assets the on-build must ship (selected pack nemotron-35
# plus the runtime notices; app/src/main/assets/licenses).
LICENCE_ASSETS = (
    "assets/licenses/OPENMDW-1.1.txt",
    "assets/licenses/nemotron-NOTICE.txt",
    "assets/licenses/nemotron-en-NOTICE.txt",
    "assets/licenses/nvidia-open-model-2025-10-24.txt",
    "assets/licenses/sherpa-onnx-APACHE-2.0.txt",
    "assets/licenses/qnn-runtime-NOTICE.txt",
    "assets/licenses/qnn-NOTICE-full.txt",  # staged from app/npu-captions
    "assets/licenses/onnxruntime-MIT.txt",
)


class InputError(Exception):
    """APK missing/unreadable/not a zip; maps to exit code 2."""


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def lib_abi(entry_name):
    """lib/<abi>/<name>.so -> (abi, name) else None."""
    parts = entry_name.split("/")
    if len(parts) != 3 or parts[0] != "lib" or not parts[2].endswith(".so"):
        return None
    return parts[1], parts[2]


def load_pins(path):
    """{name: sha256} from a pins file (name sha256 lines); InputError on bad input."""
    pins = {}
    try:
        text = Path(path).read_text()
    except OSError as exc:
        raise InputError(f"unreadable pins file {path}: {exc}") from exc
    for lineno, line in enumerate(text.splitlines(), 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split()
        if len(parts) != 2:
            raise InputError(f"{path}:{lineno}: expected 'name sha256'")
        pins[parts[0]] = parts[1].lower()
    return pins


def check_apk(path, expect_on, pins=None):
    """Return the violation lines for one APK; raise InputError on bad input."""
    pins = {**LIBQNN_PINS, SHERPA_LIB: SHERPA_PIN} if pins is None else pins
    npu_names = set(pins) | {SHERPA_LIB}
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
    npu_entries = {}  # entry name -> bytes of the NPU payload files
    try:
        with archive:
            for info in archive.infolist():
                if info.is_dir():
                    continue
                name = info.filename
                base_lower = name.rsplit("/", 1)[-1].lower()
                try:
                    data = archive.read(info)
                except (OSError, zipfile.BadZipFile) as exc:
                    raise InputError(f"unreadable entry {name} in {path}: {exc}") from exc
                placed = lib_abi(name)
                if placed is not None:
                    abi, libname = placed
                    if libname in npu_names or base_lower.startswith(NPU_PREFIXES):
                        npu_entries[name] = data
                elif any(token in base_lower for token in NPU_PREFIXES):
                    # NPU payload outside lib/<abi>/<name>.so shape: nowhere else
                    violations.append(
                        f"{path}: NPU payload outside lib/<abi>/ {name}")
                if expect_on and any(
                        base_lower.startswith(p.lower()) for p in FORBIDDEN_PREFIXES):
                    violations.append(
                        f"{path}: packaged forbidden payload {name}")
            if expect_on:
                for asset in LICENCE_ASSETS:
                    try:
                        archive.getinfo(asset)
                    except KeyError:
                        violations.append(f"{path}: missing licence/notice asset {asset}")
    except InputError:
        raise
    except (OSError, zipfile.BadZipFile) as exc:
        raise InputError(f"unreadable archive entry in {path}: {exc}") from exc

    if expect_on:
        for libname, pin in pins.items():
            entry = f"lib/{ARM64}/{libname}"
            if entry not in npu_entries:
                violations.append(f"{path}: missing {entry}")
                continue
            got = sha256(npu_entries[entry])
            if got != pin:
                violations.append(
                    f"{path}: {entry} sha256 {got} != pinned {pin}")
        entry = f"lib/{ARM64}/{SHERPA_LIB}"
        if SHERPA_LIB not in pins and entry not in npu_entries:
            violations.append(f"{path}: missing {entry}")
        for name in npu_entries:
            placed = lib_abi(name)
            if placed is None or placed[0] != ARM64:
                violations.append(
                    f"{path}: NPU payload outside {ARM64}: {name}")
            elif placed[1] not in npu_names:
                violations.append(f"{path}: NPU payload nobody pinned: {name}")
    else:
        for entry in npu_entries:
            violations.append(f"{path}: NPU payload packaged without the switch {entry}")
    return violations


def main(argv=None):
    parser = argparse.ArgumentParser(
        description=__doc__.splitlines()[0], allow_abbrev=False)
    parser.add_argument(
        "--expect", required=True, choices=("on", "off"),
        help="on: the NPU captions payload must be present and pinned; "
             "off: it must be absent")
    parser.add_argument(
        "--pins", type=Path, default=None,
        help="pins file (name sha256 per line) replacing the built-in pins")
    parser.add_argument("apks", nargs="+", type=Path, help="built APK(s) to inspect")
    args = parser.parse_args(argv)

    pins = None
    if args.pins is not None:
        try:
            pins = load_pins(args.pins)
        except InputError as exc:
            print(f"{CHECKER}: ERROR {exc}", file=sys.stderr)
            return 2

    violations = errors = 0
    for apk in args.apks:
        try:
            found = check_apk(apk, expect_on=(args.expect == "on"), pins=pins)
        except InputError as exc:
            errors += 1
            print(f"{CHECKER}: ERROR {exc}", file=sys.stderr)
            continue
        for line in found:
            violations += 1
            print(f"VIOLATION {line}")
    if violations:
        print(f"{CHECKER}: FAIL {violations} NPU captions violation(s) (--expect {args.expect})")
        return 1
    if errors:
        print(f"{CHECKER}: ERROR {errors} input problem(s)")
        return 2
    print(f"{CHECKER}: PASS 0 NPU captions violations (--expect {args.expect})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
