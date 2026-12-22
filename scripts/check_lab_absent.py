#!/usr/bin/env python3
"""Fails when lab audio (#845) is packaged in a release APK or AAB.

Usage: check_lab_absent.py [--control DEBUG.apk] RELEASE.apk|RELEASE.aab ...

Lab audio lets a WAV file replace the microphone and records the far end, so a
user build must not contain its entry points. R8 renames classes but keeps
string literals, therefore the markers are strings, searched in every DEX file
and in the manifest. --control names a debug APK that must contain all of them:
without it a renamed marker would make this check pass forever.
"""

import argparse
import sys
import zipfile

MARKERS = (
    "org.evensteven.phone.LAB_SET_AUDIO",
    "debug-sink-source.wav",
    "incall_audio_route_option_debug_sink",
    "debug_sink request on=",
)


def markers_in(path):
    """Markers found in the DEX files and manifests of one APK or AAB."""
    found, dex_count = set(), 0
    with zipfile.ZipFile(path) as archive:
        for name in archive.namelist():
            is_dex = name.endswith(".dex")
            if not is_dex and not name.endswith("AndroidManifest.xml"):
                continue
            dex_count += is_dex
            data = archive.read(name)
            for marker in MARKERS:
                # Binary manifests may store strings as UTF-16.
                if marker.encode() in data or marker.encode("utf-16-le") in data:
                    found.add(marker)
    if dex_count == 0:
        raise ValueError(f"{path}: no DEX file, nothing was checked")
    return found


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--control", help="debug APK that must contain every marker")
    parser.add_argument("artifacts", nargs="+")
    args = parser.parse_args(argv)
    failed = False
    try:
        if args.control:
            for marker in sorted(set(MARKERS) - markers_in(args.control)):
                print(f"FAIL control {args.control}: marker missing: {marker}")
                failed = True
        for path in args.artifacts:
            found = sorted(markers_in(path))
            for marker in found:
                print(f"FAIL {path}: lab audio is packaged: {marker}")
            if not found:
                print(f"OK {path}: no lab audio")
            failed = failed or bool(found)
    except (OSError, ValueError, zipfile.BadZipFile) as error:
        print(f"ERROR {error}")
        return 2
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
