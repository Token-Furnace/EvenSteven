"""Stop new native dependencies from silently entering the cellular base."""
import argparse
import struct
import sys
from pathlib import Path
from zipfile import ZipFile

# Current migration ceiling, not a list of required libraries. The alignment
# verifier independently enforces required inputs for each distribution.
# x86_64 is emulator/lab debug only (never ships in a phone release APK; the
# packaging excludes keep it out), allowlisted so the stand-in stub gate below
# also grades CT331-style stub entries under lib/x86_64/ instead of failing
# every emulator APK as "Unexpected" before the stub is even inspected.
ABIS = {"arm64-v8a", "armeabi-v7a", "x86_64"}
# A packaged .so below this size is inspected as a possible stand-in stub
# (#1091: an empty CMake stand-in libmediastreamer2.so, 1616 bytes, replaced
# the real 7.8 MiB Linphone AAR library in a release APK). Real allowlisted
# libraries are tens of KiB at the smallest (libandroidx.graphics.path.so
# ~10 KiB) and multi-MiB at the largest; 100 KiB keeps every real payload
# above the trigger while catching the 1616-byte stand-in.
STUB_MAX_BYTES = 100 * 1024
ET_DYN = 3
EM_AARCH64 = 183
EM_ARM = 40
EM_X86_64 = 62
SHT_DYNSYM = 11
# (ELF class, e_machine) per shipped ABI.
ABI_ELF = {"arm64-v8a": (2, EM_AARCH64), "armeabi-v7a": (1, EM_ARM),
           "x86_64": (2, EM_X86_64)}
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
libmediastreamer2.so libmsaaudio.so libmsamr.so libmsandroidcamera2.so libmsbcg729.so
libmswebrtc.so libortp.so libsrtp2.so libturbojpeg.so""".split())
# Live captions (#834): the call audio tap for every phone, the NPU engine and
# Qualcomm's runtime for 64-bit phones only. scripts/check_npu_captions_apk.py
# compares the engine's files with their pinned hashes.
CAPTIONS = {"libevensteven_tap.so"}
CAPTIONS_ARM64 = {"libsherpa-onnx-jni.so", "libQnnHtp.so", "libQnnSystem.so",
                  "libQnnHtpV79Skel.so", "libQnnHtpV79Stub.so"}


def _cstring(data, start):
    end = data.find(b"\x00", start)
    if end < 0:
        end = len(data)
    return data[start:end]


def _section_headers(data, elf64):
    """[(name, sh_type, offset, size, entsize)] or None when unreadable."""
    if elf64:
        e_shoff, = struct.unpack_from("<Q", data, 40)
        e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", data, 58)
        sh_fields = "<IIQQQQIIQQ"   # name type flags addr off size link info align entsize
    else:
        e_shoff, = struct.unpack_from("<I", data, 32)
        e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", data, 46)
        sh_fields = "<IIIIIIIIII"
    if not e_shoff or not e_shnum or e_shentsize < 40:
        return None
    if e_shoff + e_shentsize * e_shnum > len(data):
        return None
    raw = []
    for i in range(e_shnum):
        base = e_shoff + i * e_shentsize
        vals = struct.unpack_from(sh_fields, data, base)
        raw.append((vals[0], vals[1], vals[4], vals[5], vals[9]))
    if not 0 <= e_shstrndx < len(raw):
        return None
    _no, _t, stroff, _s, _e = raw[e_shstrndx]
    out = []
    for nameoff, sh_type, off, size, entsize in raw:
        name = _cstring(data, stroff + nameoff).decode("latin-1")
        out.append((name, sh_type, off, size, entsize))
    return out


def _dynsym_count(data, elf64):
    """Dynamic symbols in .dynsym, or None when section headers are absent."""
    got = _section_headers(data, elf64)
    if got is None:
        return None
    for name, sh_type, off, size, entsize in got:
        if name == ".dynsym" and sh_type == SHT_DYNSYM:
            if entsize <= 0 or size % entsize or off + size > len(data):
                return None
            return size // entsize
    return None


def _has_ms_export(data, elf64):
    """True when libmediastreamer2's own ms_* exports are present."""
    got = _section_headers(data, elf64)
    if got is None:
        return None
    sym = dynstr = None
    for name, sh_type, off, size, entsize in got:
        if name == ".dynsym" and sh_type == SHT_DYNSYM:
            sym = (off, size, entsize)
        elif name == ".dynstr":
            dynstr = (off, size)
    if sym is None or dynstr is None:
        return None
    off, size, entsize = sym
    stroff, _strsize = dynstr
    count = size // entsize if entsize else 0
    for i in range(1, count):
        base = off + i * entsize
        if base + entsize > len(data):
            break
        st_name, _st_info, _st_other, st_shndx = struct.unpack_from(
            "<IBBH", data, base)
        if st_shndx == 0:
            continue
        name = _cstring(data, stroff + st_name)
        if name.startswith(b"ms_"):
            return True
    return False


def _inspect_standin(name, abi, data):
    """Fail when a packaged .so is a tiny stand-in instead of the real library.

    #1091 packaged an empty CMake stand-in (1616 bytes, soname
    libmediastreamer2.so, no code and no dynamic symbols) where the Linphone
    AAR's real 7.8 MiB library belonged. A real shared object for the ABI is
    ELF, ET_DYN, the right machine, and carries dynamic symbols; the stand-in
    has none of the payload. Unreadable ELF below the trigger fails closed.
    """
    if len(data) < 64 or data[:4] != b"\x7fELF":
        raise ValueError(
            f"{name}: {len(data)}-byte packaged library is not an ELF shared "
            f"object (stand-in stub instead of the real library?)")
    ei_class = data[4]
    want_class, want_machine = ABI_ELF[abi]
    if ei_class == 1:
        elf64 = False
    elif ei_class == 2:
        elf64 = True
    else:
        raise ValueError(f"{name}: unsupported ELF class {ei_class}")
    if ei_class != want_class:
        raise ValueError(
            f"{name}: ELF class {ei_class} does not match {abi}")
    e_type, = struct.unpack_from("<H", data, 16)
    if e_type != ET_DYN:
        raise ValueError(
            f"{name}: ELF type {e_type} is not a shared object (stand-in stub?)")
    e_machine, = struct.unpack_from("<H", data, 18)
    if e_machine != want_machine:
        raise ValueError(
            f"{name}: ELF machine {e_machine} does not match {abi} "
            f"(stand-in stub?)")
    count = _dynsym_count(data, elf64)
    if count is None or count < 2:
        raise ValueError(
            f"{name}: no dynamic symbols in a {len(data)}-byte library "
            f"(stand-in stub instead of the real library?)")
    base = name.rsplit("/", 1)[-1]
    if base == "libmediastreamer2.so":
        if _has_ms_export(data, elf64) is not True:
            raise ValueError(
                f"{name}: libmediastreamer2 without its ms_* exports "
                f"(stand-in stub instead of the real library?)")


def check(path, require_cellular_base=False, allow_embedded=True):
    prefix = "base/" if path.suffix == ".aab" else ""
    seen = set()
    offenders = []
    with ZipFile(path) as package:
        for entry in package.infolist():
            name = entry.filename
            if not name.startswith(prefix) or not name.lower().endswith(".so"):
                continue
            parts = name[len(prefix):].split("/")
            allowed = BASE | SIP | CAPTIONS | (EMBEDDED if allow_embedded else set())
            if parts[1:2] == ["arm64-v8a"]:
                allowed = allowed | CAPTIONS_ARM64
            if (len(parts) != 3 or parts[0] != "lib" or parts[1] not in ABIS
                    or parts[2] not in allowed):
                raise ValueError(f"Unexpected base library {name}. Isolate optional code in a feature.")
            if name in seen:
                raise ValueError(f"Duplicate base library {name}")
            seen.add(name)
            if entry.file_size < STUB_MAX_BYTES:
                data = package.read(entry)
                _inspect_standin(name, parts[1], data)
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
    parser.add_argument("--forbid-embedded", action="store_true",
                        help="Reject embedded networking libraries (libgojni.so) as unexpected (issue #23 AAR-less legs)")
    parser.add_argument("artifacts", nargs="+", type=Path)
    args = parser.parse_intermixed_args()
    failed = False
    for artifact in args.artifacts:
        try:
            count = check(artifact, args.require_cellular_base,
                          allow_embedded=not args.forbid_embedded)
            print(artifact, count, "base libraries")
        except ValueError as exc:
            print(f"{artifact}: {exc}", file=sys.stderr)
            failed = True
    if failed:
        sys.exit(1)
