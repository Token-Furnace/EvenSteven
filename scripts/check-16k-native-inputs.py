#!/usr/bin/env python3
"""Pre-compilation 16 KiB gate for resolved prebuilt native inputs.

Inspects every native library reachable *before* app compilation:
  * directories (e.g. jniLibs source dirs) -- scanned recursively for *.so
  * .aar / .apk / .zip artifacts -- entries lib/<abi>/*.so and jni/<abi>/*.so
  * bare .so files
ABI is taken from the lib/<abi>/ or jni/<abi>/ path element, else inferred
from the ELF machine. Only shipped 64-bit ABIs are graded (--abi list; with
no --abi, every 64-bit ABI present is graded -- strictly fail-closed).
ELF32 libraries are reported, not graded. Unreadable archives, unparseable
ELFs, unsupported loose ELF machines, or a requested ABI with no graded library are failures (exit 1/2),
never silent skips.

This covers inputs AGP resolves before compilation (runtime classpath AARs
incl. transitive deps, local file deps, jniLibs sources). It cannot inspect
libraries *generated during* the build (e.g. externalNativeBuild outputs such
as libevensteven_codecs.so, libevensteven_tap.so and the baresip payload); those
remain covered by the final APK gate (scripts/verify-16k-apk.py). See
ALIGN16K.md "Early gate boundary".

Usage: check-16k-native-inputs.py [--abi arm64-v8a,x86_64] [--json] PATH...
Exit: 0 all graded inputs pass, 1 misaligned/unproven input, 2 usage/IO.
Reuses parse_elf from verify-16k-apk.py (same directory).
"""

import argparse
import hashlib
import importlib.util
import json
import sys
import zipfile
from collections import Counter
from pathlib import Path

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("verify16k", HERE / "verify-16k-apk.py")
verify16k = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify16k)

MACHINE_ABI_32 = {3: "x86", 40: "armeabi-v7a"}
GRADED_64 = verify16k.GRADED_ABIS


def elf_sha_and_grade(data: bytes, want_head: int = 262144):
    return verify16k.parse_elf(data[:want_head], hashlib.sha256(data).hexdigest(), len(data))


def abi_from_zip_entry(name: str):
    parts = name.split("/")
    if len(parts) == 3 and parts[0] in ("lib", "jni"):
        return parts[1]
    return None


def abi_from_dir_path(path: Path):
    for part in reversed(path.parts):
        if part in GRADED_64 or part == "armeabi-v7a":
            return part
    return None


def collect(path: Path):
    """Yield (display_name, abi_or_None, data_bytes) for every .so under path."""
    if path.is_dir():
        for so in sorted(path.rglob("*.so")):
            yield (str(so), abi_from_dir_path(so.parent), so.read_bytes())
    elif path.is_file() and path.suffix == ".so":
        yield (str(path), abi_from_dir_path(path.parent), path.read_bytes())
    elif path.is_file() and path.suffix in (".aar", ".apk", ".zip"):
        with zipfile.ZipFile(path) as zf:
            for info in zf.infolist():
                abi = abi_from_zip_entry(info.filename)
                if not abi or not info.filename.endswith(".so"):
                    continue
                # AARs package jni/<abi>/*.so. An asset is not a native input.
                if path.suffix == ".aar" and not info.filename.startswith("jni/"):
                    continue
                if path.suffix == ".apk" and not info.filename.startswith("lib/"):
                    continue
                yield f"{path}!{info.filename}", abi, zf.read(info)
    elif path.is_file():
        return  # jars/classes etc: not native inputs, ignored by design
    else:
        raise FileNotFoundError(f"input path does not exist: {path}")


def analyze(paths, abis, required_libs=(), forbidden_libs=()):
    result = {"abis_requested": sorted(abis), "libs": [], "errors": [], "input_error": False}
    graded_abis_found = set()
    for path in paths:
        try:
            entries = list(collect(path))
        except (OSError, ValueError, zipfile.BadZipFile) as e:
            result["input_error"] = True
            result["errors"].append(f"{path}: unreadable input: {e}")
            continue
        counts = Counter(display for display, abi, _ in entries
                         if abi in GRADED_64 and (not abis or abi in abis))
        for display, count in counts.items():
            if count > 1:
                result["errors"].append(f"duplicate native input: {display}")
        for display, abi, data in entries:
            elf = elf_sha_and_grade(data)
            # Only a recognized class/machine pair can establish a loose file's ABI.
            is_64 = data[4:5] == b"\x02"
            machines = verify16k.MACHINE_ABI if is_64 else MACHINE_ABI_32
            inferred = machines.get(elf.get("machine"))
            if abi is None and inferred is None and "error" not in elf:
                elf["error"] = f"unsupported ELF{64 if is_64 else 32} machine {elf['machine']}"
            unscoped_error = abi is None and "error" in elf
            if unscoped_error:
                result["errors"].append(f"{display}: invalid unscoped ELF: {elf['error']}")
            abi = abi or inferred
            machine_ok = inferred is not None and inferred == abi
            in_scope = (abi in GRADED_64 and (not abis or abi in abis)
                        and not verify16k.is_hexagon_skel(display, elf))
            if in_scope and elf.get("graded_16k") and machine_ok:
                graded_abis_found.add(abi)
            lib_ok = not unscoped_error
            if in_scope:
                lib_ok = (bool(elf.get("graded_16k")) and machine_ok
                          and bool(elf.get("elf_16k_ok")) and "error" not in elf)
            result["libs"].append({
                "name": display, "abi": abi, "machine": elf.get("machine"),
                "sha256": elf.get("sha256"), "graded": in_scope,
                "lib_ok": lib_ok,
                "elf_16k_ok": elf.get("elf_16k_ok"),
                "relro_16k_tail_ok": elf.get("relro_16k_tail_ok"),
                "max_pt_load_align": elf.get("max_pt_load_align"),
                "error": elf.get("error"),
            })
    if abis:
        missing = sorted(set(abis) - graded_abis_found)
        if missing:
            result["errors"].append(f"no graded 64-bit library found for requested ABI(s): {missing}")
    elif not graded_abis_found:
        result["errors"].append("no graded 64-bit libraries found in inputs (refusing vacuous pass)")
    present = {"lib/{}/{}".format(lib["abi"], Path(lib["name"]).name)
               for lib in result["libs"] if lib["graded"] and lib["lib_ok"]}
    missing_required = sorted(verify16k.required_paths(abis or graded_abis_found, required_libs) - present)
    result["required_libs"] = sorted(set(required_libs))
    result["missing_required_libs"] = missing_required
    if missing_required:
        result["errors"].append(f"required libraries absent from inputs: {missing_required}")
    entry_names = set()
    for lib in result["libs"]:
        display = lib["name"]
        entry = display.split("!", 1)[-1] if "!" in display else display
        if lib["abi"]:
            entry_names.add(f"lib/{lib['abi']}/{Path(entry).name}")
    forbidden_present = sorted(
        verify16k.required_paths(abis or graded_abis_found, forbidden_libs)
        & entry_names
    ) if forbidden_libs else []
    result["forbidden_libs"] = sorted(set(forbidden_libs))
    result["forbidden_present"] = forbidden_present
    if forbidden_present:
        result["errors"].append(f"forbidden libraries present in inputs: {forbidden_present}")
    result["failing_libs"] = [l["name"] for l in result["libs"] if not l["lib_ok"]]
    result["all_ok"] = not result["errors"] and not result["failing_libs"]
    return result


def main(argv):
    ap = argparse.ArgumentParser(description="16 KiB pre-compilation gate for native inputs")
    ap.add_argument("paths", nargs="+", type=Path)
    ap.add_argument("--abi", default=None, help="comma-separated shipped 64-bit ABIs to grade")
    ap.add_argument("--require-lib", action="append", default=None, metavar="NAME",
                    help="require NAME for all selected ABIs or ABI/NAME for one (repeatable)")
    ap.add_argument("--forbid-lib", action="append", default=None, metavar="NAME",
                    help="forbid NAME for all selected ABIs or ABI/NAME for one (repeatable)")
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args(argv[1:])
    abis = {a.strip() for a in args.abi.split(",") if a.strip()} if args.abi else set()
    required_libs = tuple(args.require_lib or ())
    forbidden_libs = tuple(args.forbid_lib or ())
    if args.abi is not None and (not abis or abis - GRADED_64):
        print(f"error: --abi only accepts 64-bit ABIs {sorted(GRADED_64)}, got {sorted(abis - GRADED_64)}", file=sys.stderr)
        return 2
    try:
        result = analyze(args.paths, abis, required_libs, forbidden_libs)
    except (OSError, ValueError, zipfile.BadZipFile) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    if args.json:
        print(json.dumps(result, indent=2))
    else:
        for l in result["libs"]:
            tag = "OK" if l["lib_ok"] else "FAIL"
            scope = "graded" if l["graded"] else "not-graded"
            print(f"  {l['name']} abi={l['abi']} elf16k={l['elf_16k_ok']} "
                  f"relro16k={l['relro_16k_tail_ok']} max_pt_align={l['max_pt_load_align']} "
                  f"sha={str(l['sha256'])[:16]} [{scope}] {tag}")
        for e in result["errors"]:
            print(f"  ERROR: {e}")
        print(f"VERDICT: {'PASS_16K_INPUTS' if result['all_ok'] else 'FAIL_16K_INPUTS'} "
              f"failing={result['failing_libs']}")
    if result["input_error"]:
        return 2
    return 0 if result["all_ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
