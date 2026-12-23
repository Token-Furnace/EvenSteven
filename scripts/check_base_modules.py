"""Stop new native dependencies from silently entering the cellular base."""
import argparse
import sys
from pathlib import Path
from zipfile import ZipFile

# Current migration ceiling, not a list of required libraries. The alignment
# verifier independently enforces required inputs for each distribution.
ABIS = {"arm64-v8a", "armeabi-v7a"}
# libsqlcipher.so: whole-database encryption for the shared #851 event log
# (Steve's Option A decision, 2026-12-21). It is the one storage foundation
# every lane writes through, not optional SIP/network code, so it belongs in
# the base APK; reviewed in the #851 :eventlog PR together with the 16 KB
# alignment proof (scripts/check-16k-native-inputs.py grades the AAR).
BASE = {"libandroidx.graphics.path.so", "libc++_shared.so", "libsqlcipher.so"}
EMBEDDED = {"libgojni.so"}
# libevensteven_codecs.so (#834) is part of the SIP payload, not of the cellular
# base: it keeps Linphone's video off the CPU and leaves together with the SDK.
SIP = set("""libZXing.so libbctoolbox.so libevensteven_codecs.so libjpeg.so libjsoncpp.so liblinphone.so
libmediastreamer2.so libmsaaudio.so libmsamr.so libmsandroidcamera2.so
libmswebrtc.so libortp.so libsrtp2.so libturbojpeg.so""".split())


# #1091: the Linphone AAR ships libmediastreamer2.so at 6.8-10.2 MB per ABI
# (arm64-v8a 7873520, armeabi-v7a 6771768, x86 7447760, x86_64 10182056).
# The CMake link stand-in for it is a ~2 KB empty ELF; when AGP staged that
# file under the real library's name the merge kept it and SIP calls died.
# Anything far below the smallest real library is the stand-in, whatever ABI.
REAL_MS2_MIN_BYTES = 1_000_000
STUB_LIBS = {"libmediastreamer2.so"}


def check(path, require_cellular_base=False):
    prefix = "base/" if path.suffix == ".aab" else ""
    seen = set()
    offenders = []
    with ZipFile(path) as package:
        for entry in package.infolist():
            name = entry.filename
            if not name.startswith(prefix) or not name.lower().endswith(".so"):
                continue
            parts = name[len(prefix):].split("/")
            if (len(parts) != 3 or parts[0] != "lib" or parts[1] not in ABIS
                    or parts[2] not in BASE | EMBEDDED | SIP):
                raise ValueError(f"Unexpected base library {name}. Isolate optional code in a feature.")
            if name in seen:
                raise ValueError(f"Duplicate base library {name}")
            seen.add(name)
            if parts[2] in STUB_LIBS and entry.file_size < REAL_MS2_MIN_BYTES:
                raise ValueError(
                    f"{name} is only {entry.file_size} bytes: the empty CMake link "
                    f"stand-in was packaged instead of the real library (#1091)")
            if require_cellular_base and parts[2] not in BASE:
                offenders.append(name)
    if offenders:
        raise ValueError(
            "Cellular base must exclude SIP/embedded networking libraries "
            f"(--require-cellular-base): {', '.join(offenders)}")
    if not seen:
        raise ValueError("No base native inventory found")
    return len(seen)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--require-cellular-base", action="store_true",
                        help="Reject legacy SIP and embedded networking libraries in the base")
    parser.add_argument("artifacts", nargs="+", type=Path)
    args = parser.parse_intermixed_args()
    failed = False
    for artifact in args.artifacts:
        try:
            count = check(artifact, args.require_cellular_base)
            print(artifact, count, "base libraries")
        except ValueError as exc:
            print(f"{artifact}: {exc}", file=sys.stderr)
            failed = True
    if failed:
        sys.exit(1)
