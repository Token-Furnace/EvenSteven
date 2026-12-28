#!/usr/bin/env python3
"""Release-time 16 KiB page-size gate for Android APKs (stdlib only, read-only).

Checks, per ABI:
  * ELF PT_LOAD alignment: every LOAD segment of a 64-bit library must have
    p_align >= 16384 and (p_vaddr - p_offset) % 16384 == 0.
  * PT_GNU_RELRO tail: the RELRO segment end rounded up to 16 KiB must not
    overlap any writable LOAD segment.
  * ZIP placement for stored entries: data offset % 16384 == 0 (deflated
    entries, used with legacy packaging, are reported as not zip-graded).
  * Optionally the official zipalign check (--require-zipalign):
    `zipalign -c -P 16 -v 4 <apk>` must pass.
  * Optionally required libraries (--require-lib, repeatable, basename):
    accept NAME for every selected ABI or ABI/NAME for one ABI.
    Duplicate ZIP entries for a graded lib name always fail closed.
  * Optionally forbidden libraries (--forbid-lib, repeatable, same grammar;
    issue #23 AAR-less legs): any matching library present fails closed.

ELF32 libraries are reported but not graded (16 KiB applies to 64-bit ABIs).

Usage: verify-16k-apk.py [--abi arm64-v8a,x86_64] [--require-lib NAME]... [--forbid-lib NAME]... [--require-zipalign] [--json] APK
Exit: 0 pass, 1 gate failure, 2 usage / I/O / no graded libraries for an ABI.

"""

import argparse
from collections import Counter
import re
import hashlib
import json
import shutil
import struct
import subprocess
import sys
import zipfile
from pathlib import Path

PAGE16 = 16384
PT_LOAD = 1
PT_GNU_RELRO = 0x6474E552
PF_W = 0x2
MACHINE_64 = {183: "AArch64", 62: "x86-64"}
MACHINE_ABI = {183: "arm64-v8a", 62: "x86_64"}


GRADED_ABIS = set(MACHINE_ABI.values())


def required_paths(abis, required):
    """Turn each library requirement into exact ZIP paths shared by both gates."""
    paths = set()
    for item in required:
        qualifier, slash, name = item.rpartition("/")
        if not re.fullmatch(r"lib[A-Za-z0-9_.+-]+\.so", name):
            raise ValueError(f"invalid required library: {item!r}")
        if slash and (qualifier not in GRADED_ABIS or qualifier not in abis):
            raise ValueError(f"required ABI is outside the check: {item!r}")
        for abi in ({qualifier} if slash else abis):
            paths.add(f"lib/{abi}/{name}")
    return paths


def is_hexagon_skel(name: str, elf: dict) -> bool:
    """Qualcomm DSP skeleton: a 32-bit Hexagon ELF (EM_QDSP6 = 164) that the DSP loads,
    not the Android linker, so ARM page size does not apply. Both name and machine must match."""
    return (re.fullmatch(r"libQnnHtpV\d+Skel\.so", name.rsplit("/", 1)[-1]) is not None
            and elf.get("machine") == 164 and "error" not in elf)


def parse_elf(head: bytes, sha: str, total_size: int) -> dict:
    out = {"sha256": sha, "size": total_size}
    if len(head) < 16 or head[:4] != b"\x7fELF":
        out["error"] = "not_elf"
        return out
    ei_class, ei_data = head[4], head[5]
    if ei_data != 1:
        out["error"] = "non_little_endian_unsupported"
        return out
    if ei_class == 1:  # ELF32: report only, 16K grading is for 64-bit ABIs
        if len(head) < 52:
            out["error"] = "truncated_header"
            return out
        e_machine, = struct.unpack_from("<H", head, 18)
        e_phoff, = struct.unpack_from("<I", head, 28)
        e_phentsize, e_phnum = struct.unpack_from("<HH", head, 42)
        out["machine"] = e_machine
        out["graded_16k"] = False
        if e_phnum and e_phentsize != 32:
            out["error"] = "invalid_phentsize"
            return out
        if e_phnum and (e_phoff < 52 or e_phoff + e_phentsize * e_phnum > min(len(head), total_size)):
            out["error"] = "program_headers_truncated"
            return out
        out["pt_load"] = []
        for i in range(e_phnum):
            p_type, p_offset, _pv, _pp, p_filesz, p_memsz, p_flags, p_align = struct.unpack_from(
                "<IIIIIIII", head, e_phoff + i * e_phentsize)
            if p_type == PT_LOAD:
                out["pt_load"].append({"index": i, "flags": p_flags, "p_offset": p_offset,
                                        "p_filesz": p_filesz, "p_memsz": p_memsz, "p_align": p_align})
        out["elf_16k_ok"] = None
        return out
    if ei_class != 2:
        out["error"] = f"elf_class_{ei_class}_unsupported"
        return out
    if len(head) < 64:
        out["error"] = "truncated_header"
        return out
    e_machine, = struct.unpack_from("<H", head, 18)
    e_phoff, = struct.unpack_from("<Q", head, 32)
    e_phentsize, e_phnum = struct.unpack_from("<HH", head, 54)
    out["machine"] = e_machine
    out["machine_name"] = MACHINE_64.get(e_machine, str(e_machine))
    out["graded_16k"] = e_machine in MACHINE_64
    if e_phnum and e_phentsize != 56:
        out["error"] = "invalid_phentsize"
        return out
    if e_phnum and (e_phoff < 64 or e_phoff + e_phentsize * e_phnum > min(len(head), total_size)):
        out["error"] = "program_headers_truncated"
        return out
    if struct.unpack_from("<H", head, 16)[0] != 3:  # ET_DYN
        out["error"] = "not_shared_object"
        return out
    loads, relro_ends = [], []
    for i in range(e_phnum):
        p_type, p_flags, p_offset, p_vaddr, _paddr, p_filesz, p_memsz, p_align = struct.unpack_from(
            "<IIQQQQQQ", head, e_phoff + i * e_phentsize)
        if p_type == PT_LOAD:
            if p_filesz > p_memsz or p_offset + p_filesz > total_size:
                out["error"] = f"invalid_load_extent_{i}"
                return out
            loads.append({
                "index": i, "flags": p_flags, "p_offset": p_offset, "p_vaddr": p_vaddr,
                "p_filesz": p_filesz, "p_memsz": p_memsz, "p_align": p_align,
                "align_ok_16k": p_align >= PAGE16 and p_align & (p_align - 1) == 0,
                "congruent_16k": (p_vaddr - p_offset) % PAGE16 == 0,
                "congruent_full": p_align > 0 and (p_vaddr - p_offset) % p_align == 0,
            })
        elif p_type == PT_GNU_RELRO:
            relro_ends.append(p_vaddr + p_memsz)
    relro_ok = True
    for end in relro_ends:
        rounded = (end + PAGE16 - 1) // PAGE16 * PAGE16
        if rounded == end:
            continue
        for seg in loads:
            if not (seg["flags"] & PF_W):
                continue
            lo = max(end, seg["p_vaddr"])
            hi = min(rounded, seg["p_vaddr"] + seg["p_memsz"])
            if lo < hi:
                relro_ok = False
    out["pt_load"] = loads
    out["relro_ends"] = relro_ends
    out["relro_16k_tail_ok"] = relro_ok
    out["elf_16k_ok"] = bool(loads) and relro_ok and all(
        s["align_ok_16k"] and s["congruent_16k"] and s["congruent_full"] for s in loads)
    out["max_pt_load_align"] = max((s["p_align"] for s in loads), default=0)
    return out


def zip_data_offset(raw, header_offset: int) -> int:
    raw.seek(header_offset)
    lh = raw.read(30)
    if len(lh) < 30 or lh[:4] != b"PK\x03\x04":
        return -1
    nlen, elen = struct.unpack_from("<HH", lh, 26)
    return header_offset + 30 + nlen + elen


def analyze_apk(path: Path, abis: set, required_libs=(), forbidden_libs=()) -> dict:
    result = {"apk": str(path), "apk_sha256": None, "abis_requested": sorted(abis), "libs": []}
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    result["apk_sha256"] = h.hexdigest()
    present = set()
    all_lib_names = set()
    with zipfile.ZipFile(path) as zf, path.open("rb") as raw:
        for info in zf.infolist():
            if not info.filename.endswith(".so") or not info.filename.startswith("lib/"):
                continue
            parts = info.filename.split("/")
            if len(parts) != 3:
                continue
            abi = parts[1]
            present.add(abi)
            all_lib_names.add(info.filename)
            if abis and abi not in abis:
                continue
            sha = hashlib.sha256()
            head = bytearray()
            total = 0
            with zf.open(info, "r") as fh:
                while True:
                    chunk = fh.read(1 << 16)
                    if not chunk:
                        break
                    sha.update(chunk)
                    total += len(chunk)
                    if len(head) < 262144:
                        head += chunk[:262144 - len(head)]
            elf = parse_elf(bytes(head), sha.hexdigest(), total)
            stored = info.compress_type == zipfile.ZIP_STORED
            data_off = zip_data_offset(raw, info.header_offset)
            zip16k = (data_off % PAGE16 == 0) if (stored and data_off >= 0) else None
            graded = (bool(elf.get("graded_16k"))
                      and MACHINE_ABI.get(elf.get("machine")) == abi)
            lib_ok = abi not in GRADED_ABIS or (graded and bool(elf.get("elf_16k_ok")))
            lib_ok = lib_ok and (not stored or zip16k is True)
            dsp = is_hexagon_skel(info.filename, elf)
            lib_ok = lib_ok or dsp
            result["libs"].append({
                "name": info.filename, "abi": abi,
                "compress_type": "stored" if stored else "deflated",
                "zip_data_offset": data_off, "zip_align_16k": zip16k,
                "graded_16k": graded, "lib_ok": lib_ok, "elf": elf, "dsp": dsp,
            })
    result["abis_present"] = sorted(present)
    missing = sorted(set(abis) - present) if abis else []
    ungraded = sorted({l["abi"] for l in result["libs"]
                       if l["abi"] in ("arm64-v8a", "x86_64") and not l["graded_16k"] and not l["dsp"]})
    graded_abis = {l["abi"] for l in result["libs"] if l["graded_16k"]}
    result["failing_libs"] = [l["name"] for l in result["libs"] if not l["lib_ok"]]
    counts = Counter(lib["name"] for lib in result["libs"])
    duplicates = sorted(name for name, count in counts.items() if count > 1)
    valid = {lib["name"] for lib in result["libs"] if lib["graded_16k"]}
    missing_required = sorted(required_paths(abis or graded_abis, required_libs) - valid)
    result["duplicate_libs"] = duplicates
    result["required_libs"] = sorted(set(required_libs))
    result["missing_required_libs"] = missing_required
    forbidden_present = sorted(
        required_paths(abis or present, forbidden_libs) & all_lib_names
    ) if forbidden_libs else []
    result["forbidden_libs"] = sorted(set(forbidden_libs))
    result["forbidden_present"] = forbidden_present
    result["errors"] = []
    if missing:
        result["errors"].append(f"requested ABI(s) absent from APK: {missing}")
    if ungraded:
        result["errors"].append(f"unreadable or wrong-architecture ELF in ABI(s): {ungraded}")
    result["no_graded_abi"] = not graded_abis or bool(missing)
    if not graded_abis:
        result["errors"].append("no graded 64-bit libraries found")
    if duplicates:
        result["errors"].append(f"duplicate ZIP entries in graded scope: {duplicates}")
    if missing_required:
        result["errors"].append(f"required libraries absent: {missing_required}")
    if forbidden_present:
        result["errors"].append(f"forbidden libraries present: {forbidden_present}")
    result["all_ok"] = not result["errors"] and not result["failing_libs"]
    return result


def run_zipalign(apk: Path, zipalign: str) -> subprocess.CompletedProcess:
    return subprocess.run([zipalign, "-c", "-P", "16", "-v", "4", str(apk)],
                          capture_output=True, text=True, timeout=120)


def main(argv) -> int:
    ap = argparse.ArgumentParser(description="16 KiB APK release gate (PT_LOAD/RELRO/ZIP)")
    ap.add_argument("apk", type=Path)
    ap.add_argument("--abi", default=None,
                    help="comma-separated ABI filter, e.g. arm64-v8a,x86_64 (default: all present)")
    ap.add_argument("--require-lib", action="append", default=None, metavar="NAME",
                    help="require NAME for all selected ABIs or ABI/NAME for one (repeatable)")
    ap.add_argument("--forbid-lib", action="append", default=None, metavar="NAME",
                    help="forbid NAME for all selected ABIs or ABI/NAME for one (repeatable)")
    ap.add_argument("--require-zipalign", action="store_true",
                    help="also require `zipalign -c -P 16 -v 4` to pass")
    ap.add_argument("--zipalign", default=None, help="path to zipalign (default: $ZIPALIGN or PATH)")
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args(argv[1:])
    abis = {a.strip() for a in args.abi.split(",") if a.strip()} if args.abi else set()
    required_libs = tuple(args.require_lib or ())
    forbidden_libs = tuple(args.forbid_lib or ())
    if args.abi is not None and (not abis or abis - GRADED_ABIS):
        print(f"error: select 64-bit ABIs from {sorted(GRADED_ABIS)}", file=sys.stderr)
        return 2
    try:  # fail on malformed forbidden names before grading anything
        required_paths(GRADED_ABIS, forbidden_libs)
    except ValueError as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    zipalign_bin = args.zipalign or __import__("os").environ.get("ZIPALIGN") or shutil.which("zipalign")
    if args.require_zipalign and not zipalign_bin:
        print("error: --require-zipalign given but no zipalign binary found "
              "(set --zipalign or $ZIPALIGN)", file=sys.stderr)
        return 2
    try:
        result = analyze_apk(args.apk, abis, required_libs, forbidden_libs)
    except (OSError, ValueError, zipfile.BadZipFile) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    zipalign_ok = None
    if args.require_zipalign:
        try:
            proc = run_zipalign(args.apk, zipalign_bin)
        except subprocess.TimeoutExpired as e:
            print(f"error: zipalign timed out after {e.timeout} seconds", file=sys.stderr)
            return 2
        except OSError as e:
            print(f"error: cannot run zipalign: {e}", file=sys.stderr)
            return 2
        zipalign_ok = proc.returncode == 0
        result["zipalign_ok"] = zipalign_ok
        if not zipalign_ok:
            result["errors"].append("zipalign -c -P 16 -v 4 failed")
    result["verdict_ok"] = result["all_ok"] and not result["errors"]
    if args.json:
        print(json.dumps(result, indent=2))
    else:
        print(f"APK {result['apk']} sha256={result['apk_sha256']} abis={result['abis_present']}")
        for l in result["libs"]:
            elf = l["elf"]
            print(f"  {l['name']} [{l['compress_type']}] zip16k={l['zip_align_16k']} "
                  f"elf16k={elf.get('elf_16k_ok')} relro16k={elf.get('relro_16k_tail_ok')} "
                  f"max_pt_align={elf.get('max_pt_load_align')} sha={elf.get('sha256', '')[:16]} "
                  f"{'OK' if l['lib_ok'] else 'FAIL'}")
            for s in elf.get("pt_load", []):
                if s.get("align_ok_16k") is False or s.get("congruent_full") is False:
                    print(f"    PT_LOAD#{s['index']} flags={s['flags']} p_align={s['p_align']} "
                          f"p_offset=0x{s['p_offset']:x} p_vaddr=0x{s['p_vaddr']:x} "
                          f"congruent16k={s.get('congruent_16k')} congruent={s.get('congruent_full')}")
        if zipalign_ok is not None:
            print(f"  zipalign -c -P 16 -v 4: {'OK' if zipalign_ok else 'FAIL'}")
        for e in result["errors"]:
            print(f"  ERROR: {e}")
        print(f"VERDICT: {'PASS_16K' if result['verdict_ok'] else 'FAIL_16K'} "
              f"failing={result['failing_libs']}")
    if result["no_graded_abi"] and not result["failing_libs"]:
        return 2
    return 0 if result["verdict_ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
