#!/usr/bin/env python3
"""Repackage the pinned Linphone SDK AAR with the EvenSteven #831 volume-hack no-op.

Normal mode pins org.linphone:linphone-sdk-android:5.5.52 AAR bytes. The
explicit F-Droid source-built mode instead requires the digest passed from the
same coordinate in mavenLocal, checks the statically linked G.729 codec in
both native ABIs, then applies the same class and JNI checks.
Its Java class org.linphone.mediastream.MediastreamerAndroidContext runs an
adjustSuggestedStreamVolume + adjustStreamVolume pair from native soundcard
open (see MediastreamerAndroidContext.java next to this script). On a route
switch the pair can land on different devices and step the call volume.

This script takes the upstream AAR, compiles the patched Java source against it,
replaces that class in its classes.jar and repacks the AAR. In normal mode it
also replaces org.linphone.core.BuildConfig, whose plugin list gets the G.729
plugin (BuildConfig.java next to this script). Source-built mode keeps that
class untouched because G.729 is linked into mediastreamer2. Every other entry
keeps its upstream data; the output is written deterministically
(fixed entry order and timestamps) so the same inputs and toolchain give the
same bytes.

Usage:
  build-linphone-aar.py --upstream AAR --android-jar ANDROID_JAR --output AAR

--android-jar is the android.jar of the project compile SDK (Android classes
the Java source references outside the SDK itself).
"""

import argparse
import hashlib
import os
import re
import stat
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

CLASS_ENTRY = "org/linphone/mediastream/MediastreamerAndroidContext.class"
# The pinned upstream artifact this patch is written against. A different
# AAR must be reviewed, not silently compiled from this source snapshot.
#
# Linphone initially uploaded 5.5.52 twice under the same version (2026-12-23 and
# 2026-12-24 21:56:44Z). Both files were compared entry by entry: 91 of 99
# entries are identical, including classes.jar and every Linphone library.
# Only libjpeg.so and libturbojpeg.so differ (each for 4 ABIs): the build date
# in their version text and the addresses that move with it. Caches and builder
# images hold the first file, the second was later replaced too.
# Dec 27 rebuild vs Dec 23: 91 identical entries again. Only the same eight
# JPEG libraries changed. Their sizes and instruction mnemonic sequences
# match across all four ABIs. Build IDs, data layout and operands differ.
# The only changed printable strings (10+ bytes) are the build dates.
UPSTREAM_SHA256 = (
    "15ff4214fad0f4b2ebeff25c33d9922e1aefb32cc0e4a93136cd1d3b03e3ff84",  # 2026-12-27
    "2fee0d0defba7a1932ab59402543d032391e0b24b7e503ab64bbcf3672947188",  # 2026-12-23
    "18c5384759513e2fe0f219d656d11266efe0d75b55b6c220fd324bfa3d5a1c16",  # 2026-12-24
)
FIXED_DATE = (1980, 1, 1, 0, 0, 0)
# The pinned SDK classes are Java 17 (class file major 61).
JAVA_RELEASE = "17"
# Literal names that must not survive in the patched class: the two adjust
# methods used by the upstream body and setStreamVolume, which could replace
# the hack with an equally volume-changing call.
FORBIDDEN_NAMES = (b"adjustStreamVolume", b"adjustSuggestedStreamVolume", b"setStreamVolume")

BUILD_CONFIG_ENTRY = "org/linphone/core/BuildConfig.class"
BUILD_CONFIG_SOURCE = Path(__file__).with_name("BuildConfig.java")
# The only plugin this patch adds to the list the SDK opens.
ADDED_PLUGINS = {b"libmsbcg729.so"}


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def read_entries(path):
    """[(ZipInfo, bytes)] in archive order; duplicate names are refused."""
    with zipfile.ZipFile(path) as z:
        entries = [(info, z.read(info)) for info in z.infolist()]
    names = [info.filename for info, _ in entries]
    duplicates = sorted({name for name in names if names.count(name) > 1})
    if duplicates:
        sys.exit(f"{path}: duplicate zip entries {duplicates} (reader-dependent, refused)")
    for info, _ in entries:
        mode = info.external_attr >> 16
        if mode and not (stat.S_ISREG(mode) or stat.S_ISDIR(mode)):
            sys.exit(f"{path}: entry {info.filename} is not a plain file or directory (mode {oct(mode)})")
    return entries


def write_entries(path, entries):
    """Deterministic zip: original order and entry data, fixed timestamps.

    Entry permissions are kept; the 'extra' field is dropped on purpose: it can
    carry zipalign padding or zip64 offsets that no longer apply after the data
    is re-compressed.
    """
    tmp = path.with_name(path.name + ".tmp")
    with zipfile.ZipFile(tmp, "w") as z:
        for info, data in entries:
            out = zipfile.ZipInfo(info.filename, date_time=FIXED_DATE)
            out.compress_type = info.compress_type
            out.create_system = info.create_system
            out.external_attr = info.external_attr
            out.internal_attr = info.internal_attr
            z.writestr(out, data, compresslevel=6)
    os.replace(tmp, path)


def replace_entry(entries, name, data):
    if sum(1 for info, _ in entries if info.filename == name) != 1:
        sys.exit(f"expected exactly one {name}")
    return [(info, data if info.filename == name else old) for info, old in entries]


def javap_members(class_file):
    """Member signature set (declaration + descriptor), ignoring method bodies."""
    out = subprocess.run(
        ["javap", "-p", "-s", str(class_file)], capture_output=True, text=True
    )
    if out.returncode != 0:
        sys.exit(f"javap failed on {class_file}:\n{out.stdout}{out.stderr}")
    members, pending = set(), None
    for line in out.stdout.splitlines():
        stripped = line.strip()
        if line.startswith("  ") and stripped.endswith(";") and not stripped.startswith("descriptor:"):
            pending = stripped
        elif stripped.startswith("descriptor:") and pending:
            members.add((pending, stripped))
            pending = None
    return members


def build_config_class(tmp, classes_jar, upstream, source_built=False):
    """Add the plugin in normal mode; retain source-built static-codec config."""
    upstream_plugins = re.findall(rb"lib[A-Za-z0-9_]+\.so", upstream)
    if source_built:
        if len(upstream_plugins) != len(set(upstream_plugins)):
            sys.exit("source-built SDK BuildConfig contains duplicate plugin names")
        if ADDED_PLUGINS & set(upstream_plugins):
            sys.exit("source-built SDK BuildConfig loads a G.729 plugin, but G.729 is built in")
        return upstream

    upstream_file = tmp / "upstream-BuildConfig.class"
    upstream_file.write_bytes(upstream)
    out_dir = tmp / "build-config"
    proc = subprocess.run(
        ["javac", f"--release={JAVA_RELEASE}", "-nowarn", "-classpath", str(classes_jar),
         "-d", str(out_dir), str(BUILD_CONFIG_SOURCE)], capture_output=True, text=True)
    if proc.returncode != 0:
        sys.exit("javac failed:\n" + (proc.stdout + proc.stderr))
    patched_file = out_dir / BUILD_CONFIG_ENTRY
    patched = patched_file.read_bytes()
    if javap_members(upstream_file) != javap_members(patched_file):
        sys.exit("BuildConfig members differ from upstream; review BuildConfig.java")
    plugin_lists = [upstream_plugins, re.findall(rb"lib[A-Za-z0-9_]+\.so", patched)]
    plugins = [set(items) for items in plugin_lists]
    if ADDED_PLUGINS & plugins[0] or plugins[1] != plugins[0] | ADDED_PLUGINS:
        sys.exit(f"SDK plugin list changed: upstream={sorted(plugins[0])} patched={sorted(plugins[1])}; "
                 "review BuildConfig.java")
    return patched


def check_source_built_g729_entries(aar_entries):
    required = {f"jni/{abi}/{library}" for abi in ("arm64-v8a", "armeabi-v7a")
                for library in ("liblinphone.so", "libmediastreamer2.so")}
    payloads = {info.filename: data for info, data in aar_entries}
    missing = required - set(payloads)
    if missing:
        sys.exit(f"source-built SDK is missing native libraries: {sorted(missing)}")
    invalid = sorted(name for name in required if not payloads[name].startswith(b"\x7fELF"))
    if invalid:
        sys.exit(f"source-built SDK has invalid native libraries: {invalid}")
    markers = (b"ms_bcg729_enc_desc", b"ms_bcg729_dec_desc", b"bcg729Encoder", b"bcg729Decoder")
    for abi in ("arm64-v8a", "armeabi-v7a"):
        native = payloads[f"jni/{abi}/libmediastreamer2.so"]
        missing_markers = [marker.decode() for marker in markers if marker not in native]
        if missing_markers:
            sys.exit(f"source-built SDK {abi} lacks built-in G.729 codec markers: {missing_markers}")


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--upstream", required=True, type=Path, help="upstream Linphone SDK AAR")
    ap.add_argument("--android-jar", required=True, type=Path, help="android.jar of the compile SDK")
    ap.add_argument(
        "--source-built",
        action="store_true",
        help="accept the explicitly selected F-Droid source-built Linphone AAR after structural checks",
    )
    ap.add_argument("--expected-sha256", help="digest of the source-built AAR resolved from mavenLocal")
    ap.add_argument("--source", type=Path, default=Path(__file__).with_name(
        "MediastreamerAndroidContext.java"), help="patched Java source")
    ap.add_argument("--output", required=True, type=Path, help="patched AAR to write")
    args = ap.parse_args()

    for p in (args.upstream, args.android_jar, args.source):
        if not p.is_file():
            sys.exit(f"missing input: {p}")
    if args.source_built:
        if not args.expected_sha256 or not re.fullmatch(r"[0-9a-f]{64}", args.expected_sha256):
            sys.exit("source-built mode requires --expected-sha256 with 64 lowercase hex digits")
    elif args.expected_sha256 is not None:
        sys.exit("--expected-sha256 is only valid with --source-built")
    upstream_sha = sha256(args.upstream)
    if args.source_built and upstream_sha != args.expected_sha256:
        sys.exit(f"source-built AAR digest mismatch: got {upstream_sha}, expected {args.expected_sha256}")
    if not args.source_built and upstream_sha not in UPSTREAM_SHA256:
        sys.exit(
            "upstream AAR is not the pinned artifact: sha256 "
            f"{upstream_sha} is not one of {', '.join(UPSTREAM_SHA256)}; review the new SDK and update "
            "the patch source and this pin together"
        )

    aar_entries = read_entries(args.upstream)
    if args.source_built:
        check_source_built_g729_entries(aar_entries)
    if sum(1 for info, _ in aar_entries if info.filename == "classes.jar") != 1:
        sys.exit("upstream AAR must contain exactly one classes.jar")

    with tempfile.TemporaryDirectory(prefix="linphone-patch-") as tmp:
        tmp = Path(tmp)
        classes_jar = tmp / "classes.jar"
        classes_jar.write_bytes(dict((info.filename, data) for info, data in aar_entries)["classes.jar"])
        class_entries = read_entries(classes_jar)
        if sum(1 for info, _ in class_entries if info.filename == CLASS_ENTRY) != 1:
            sys.exit(f"upstream classes.jar must contain exactly one {CLASS_ENTRY}")
        upstream_class = tmp / "upstream.class"
        upstream_class.write_bytes(dict((info.filename, data) for info, data in class_entries)[CLASS_ENTRY])

        out_dir = tmp / "classes"
        cmd = [
            "javac", f"--release={JAVA_RELEASE}", "-nowarn",
            # Keep the upstream codegen style (StringBuilder, not indy string
            # concat) so the patched class differs only where the source does.
            "-XDstringConcat=inline",
            "-classpath", f"{classes_jar}:{args.android_jar}",
            "-d", str(out_dir), str(args.source),
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True)
        if proc.returncode != 0:
            sys.exit("javac failed:\n" + (proc.stdout + proc.stderr))
        produced = sorted(p.relative_to(out_dir).as_posix() for p in out_dir.rglob("*.class"))
        # Nested classes come out of the same source file. They are not
        # replaced, but javac must produce the same set upstream ships.
        stem = CLASS_ENTRY[: -len(".class")]
        upstream_set = sorted(
            info.filename for info, _ in class_entries
            if info.filename == CLASS_ENTRY or info.filename.startswith(stem + "$")
        )
        if produced != upstream_set:
            sys.exit(f"expected exactly {upstream_set} from javac, got {produced}")
        upstream_data = dict((info.filename, data) for info, data in class_entries)
        for name in upstream_set:
            if any(needle in upstream_data[name] for needle in FORBIDDEN_NAMES) and name != CLASS_ENTRY:
                sys.exit(f"nested class {name} references a volume-changing method")
        patched_class = (out_dir / CLASS_ENTRY).read_bytes()
        patched_class_file = out_dir / CLASS_ENTRY

        # The patch must keep every member of the upstream class (same JNI
        # surface); only the body of hackVolumeOnStream may differ.
        upstream_members = javap_members(upstream_class)
        patched_members = javap_members(patched_class_file)
        if upstream_members != patched_members:
            sys.exit(
                "member signatures changed: "
                f"missing={sorted(upstream_members - patched_members)} "
                f"added={sorted(patched_members - upstream_members)}"
            )

        # The patched class must not reference a volume-changing method at all.
        for needle in FORBIDDEN_NAMES:
            if needle in patched_class:
                sys.exit(f"patched class still references {needle.decode()}")

        if sum(1 for info, _ in class_entries if info.filename == BUILD_CONFIG_ENTRY) != 1:
            sys.exit(f"upstream classes.jar must contain exactly one {BUILD_CONFIG_ENTRY}")
        patched_build_config = build_config_class(
            tmp,
            classes_jar,
            dict((info.filename, data) for info, data in class_entries)[BUILD_CONFIG_ENTRY],
            source_built=args.source_built,
        )

        new_classes_jar = tmp / "classes-patched.jar"
        write_entries(new_classes_jar, replace_entry(
            replace_entry(class_entries, CLASS_ENTRY, patched_class),
            BUILD_CONFIG_ENTRY, patched_build_config))
        write_entries(args.output, replace_entry(aar_entries, "classes.jar", new_classes_jar.read_bytes()))

    # Verify the written output (not the in-memory copies): exactly one entry
    # changed against upstream and the inner classes are the patched ones.
    out_entries = read_entries(args.output)
    if len(out_entries) != len(aar_entries):
        sys.exit("output entry count differs from upstream")
    changed = [a.filename for (a, b), (_, d) in zip(aar_entries, out_entries) if b != d]
    if changed != ["classes.jar"]:
        sys.exit(f"unexpected changed entries: {changed}")
    with zipfile.ZipFile(args.output) as z:
        inner = z.read("classes.jar")
    with tempfile.TemporaryDirectory(prefix="linphone-verify-") as tmp:
        inner_path = Path(tmp) / "classes.jar"
        inner_path.write_bytes(inner)
        inner_entries = read_entries(inner_path)
    if [info.filename for info, _ in inner_entries] != [info.filename for info, _ in class_entries]:
        sys.exit("output classes.jar entry list differs from upstream")
    changed = {a.filename: d for (a, b), (_, d) in zip(class_entries, inner_entries) if b != d}
    expected_inner_changed = {CLASS_ENTRY: patched_class}
    if not args.source_built:
        expected_inner_changed[BUILD_CONFIG_ENTRY] = patched_build_config
    if changed != expected_inner_changed:
        sys.exit(f"output AAR does not carry exactly the patched classes: {sorted(changed)}")

    inputs = [args.upstream, args.source, BUILD_CONFIG_SOURCE, Path(__file__), args.android_jar]
    fingerprint = hashlib.sha256("".join(sha256(p) for p in inputs).encode()).hexdigest()
    print(f"upstream-sha256: {sha256(args.upstream)}")
    print(f"inputs-fingerprint: {fingerprint}")
    print(f"patched-aar-sha256: {sha256(args.output)}")
    print(f"patched-aar: {args.output}")


if __name__ == "__main__":
    main()
