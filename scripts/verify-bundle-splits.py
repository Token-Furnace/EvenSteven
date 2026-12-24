#!/usr/bin/env python3
"""16 KiB gate for bundletool-generated APK splits (.apks archives, stdlib only).

A .apks file is a zip of APKs. For each inner APK this reuses the per-APK
logic of verify-16k-apk.py (imported from this directory, same pattern as
check-16k-native-inputs.py) and aggregates at the device-selected set level:

  * Only APKs whose entries include at least one graded 64-bit library path
    (lib/<arm64-v8a|x86_64>/*.so, see classify_apk_entries) are graded.
    Config splits with no native libraries are printed as
    SKIPPED_NO_LIBS and never fail the run -- verify-16k-apk.py alone
    exits 2 on those by design, which is why this aggregation exists.
  * A path-graded APK whose libraries turn out unreadable, wrong-machine
    or misaligned still FAILS (fail closed): classification by entry name
    decides skip-vs-grade, the ELF checks decide pass-vs-fail.
  * --require-lib names (basename, or ABI/NAME, repeatable) must be
    present in the union of graded_16k libraries over all graded APKs.

Usage: verify-bundle-splits.py [--abi arm64-v8a,x86_64]
           [--require-lib NAME]... [--require-zipalign] [--zipalign PATH]
           [--bundle FILE] [--device-spec FILE]
           [--bundletool-version V] [--bundletool-sha256 SHA]
           [--inventory-json PATH] APKS...
Exit: 0 at least one graded APK exists, all graded APKs pass, required
libraries present; 1 gate failure (a graded APK fails, no graded APKs,
required library absent); 2 usage / I/O (missing or unreadable .apks,
invalid --abi/--require-lib, --require-zipalign without a zipalign binary).
"""

import argparse
import hashlib
import importlib.util
import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("verify16k", HERE / "verify-16k-apk.py")
verify16k = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify16k)

GRADED_ABIS = verify16k.GRADED_ABIS


def _graded_entry_abi(name, abis):
    """ABI of a graded library entry path, or None (pure; names only)."""
    parts = name.split("/")
    if len(parts) != 3 or parts[0] != "lib" or parts[1] not in abis:
        return None
    if not parts[2].endswith(".so") or parts[2] == ".so":
        return None
    return parts[1]


def classify_apk_entries(names, abis=None):
    """True if any entry is a graded 64-bit library path (pure; no ELF read).

    abis=None or empty means every graded 64-bit ABI (verify-16k-apk.py's
    unfiltered semantics)."""
    allowed = set(abis) if abis else GRADED_ABIS
    return any(_graded_entry_abi(name, allowed) for name in names)


def graded_lib_basenames(names, abis=None):
    """Basenames of graded library paths in names (pure; no ELF read)."""
    allowed = set(abis) if abis else GRADED_ABIS
    return {Path(name).name for name in names if _graded_entry_abi(name, allowed)}


def aggregate(results, required_libs=(), forbidden_libs=()):
    """Pure aggregation over per-APK results.

    Each result: {"name", "has_graded_libs", "ok", "graded_libs"} where
    graded_libs holds full entry paths (lib/<abi>/<name>.so) of libraries
    verify-16k-apk.py graded. Only has_graded_libs results contribute to
    (or can fail) the verdict, and only their graded_libs count towards
    required_libs (NAME matches any ABI, ABI/NAME matches that ABI) and
    forbidden_libs (same grammar; issue #23 AAR-less legs).
    """
    graded = [r for r in results if r["has_graded_libs"]]
    basenames, abi_names = set(), set()
    for r in graded:
        for entry in r.get("graded_libs", ()):
            parts = str(entry).split("/")
            basenames.add(parts[-1])
            if len(parts) == 3 and parts[0] == "lib":
                abi_names.add(f"{parts[1]}/{parts[2]}")
    missing = sorted(
        req for req in set(required_libs)
        if req not in abi_names and ("/" in req or req not in basenames))
    forbidden_paths = verify16k.required_paths(GRADED_ABIS, forbidden_libs) \
        if forbidden_libs else set()
    forbidden_present = sorted(
        {entry for r in graded for entry in r.get("graded_libs", ())
         if entry in forbidden_paths}
    )
    failed = [r["name"] for r in graded if not r["ok"]]
    errors = []
    if not graded:
        errors.append("no APK in the set has graded 64-bit libraries (refusing vacuous pass)")
    errors.extend(f"graded APK failed: {name}" for name in failed)
    if missing:
        errors.append(f"required libraries absent from graded libs: {missing}")
    if forbidden_present:
        errors.append(f"forbidden libraries present in graded libs: {forbidden_present}")
    return {
        "verdict_ok": not errors,
        "graded_apks": len(graded),
        "skipped_apks": len(results) - len(graded),
        "failed_apks": failed,
        "missing_required_libs": missing,
        "forbidden_libs": sorted(set(forbidden_libs)),
        "forbidden_present": forbidden_present,
        "errors": errors,
    }


def _zipalign_ok(apk_path, zipalign_bin):
    """(ok, error). A zipalign failure is a graded-APK failure, not usage."""
    try:
        proc = verify16k.run_zipalign(apk_path, zipalign_bin)
    except (OSError, subprocess.TimeoutExpired) as e:
        return False, f"zipalign could not run: {e}"
    return proc.returncode == 0, None if proc.returncode == 0 else "zipalign -c -P 16 -v 4 failed"


def _sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def _sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def build_inventory(results, verdict, bundletool=None, device_spec=None,
                    bundle_sha256=None):
    """Inventory dict for --inventory-json, from analyze_apks result entries."""
    apks = []
    for r in results:
        apks.append({
            "name": r["name"],
            "sha256": r.get("sha256"),
            "status": r.get("status", "graded" if r["has_graded_libs"] else "skipped_no_libs"),
            "ok": bool(r["ok"]),
            "libraries": list(r.get("libraries", ())),
            "zipalign_ok": r.get("zipalign_ok"),
        })
    return {
        "bundletool": bundletool,
        "device_spec": device_spec,
        "bundle_sha256": bundle_sha256,
        "verdict": "PASS_16K_BUNDLE" if verdict["verdict_ok"] else "FAIL_16K_BUNDLE",
        "verdict_ok": bool(verdict["verdict_ok"]),
        "graded_apks": verdict["graded_apks"],
        "skipped_apks": verdict["skipped_apks"],
        "failed_apks": list(verdict["failed_apks"]),
        "missing_required_libs": list(verdict["missing_required_libs"]),
        "forbidden_libs": list(verdict.get("forbidden_libs", ())),
        "forbidden_present": list(verdict.get("forbidden_present", ())),
        "apks": apks,
    }


def analyze_apks(apks_paths, abis, zipalign_bin=None, require_zipalign=False):
    """Grade every inner APK; return (results, io_errors, lines)."""
    results, io_errors, lines = [], [], []
    with tempfile.TemporaryDirectory(prefix="verify-bundle-splits-") as tmp:
        for apks_path in apks_paths:
            try:
                outer = zipfile.ZipFile(apks_path)
                infos = outer.infolist()
            except (OSError, ValueError, RuntimeError, zipfile.BadZipFile) as e:
                io_errors.append(f"{apks_path}: unreadable .apks: {e}")
                lines.append(f"ERROR: {apks_path}: unreadable .apks: {e}")
                continue
            with outer:
                for info in infos:
                    if not info.filename.endswith(".apk"):
                        continue
                    label = f"{apks_path}!{info.filename}"
                    try:
                        data = outer.read(info)
                        with zipfile.ZipFile(io.BytesIO(data)) as inner:
                            names = inner.namelist()
                    except (OSError, ValueError, RuntimeError, zipfile.BadZipFile) as e:
                        results.append({"name": label, "has_graded_libs": True,
                                        "ok": False, "graded_libs": (),
                                        "sha256": _sha256_bytes(data),
                                        "status": "graded", "libraries": (),
                                        "zipalign_ok": None})
                        lines.append(f"APK {label} FAIL_16K unreadable inner APK: {e}")
                        continue
                    if not classify_apk_entries(names, abis):
                        results.append({"name": label, "has_graded_libs": False,
                                        "ok": True, "graded_libs": (),
                                        "sha256": _sha256_bytes(data),
                                        "status": "skipped_no_libs", "libraries": (),
                                        "zipalign_ok": None})
                        lines.append(f"APK {label} SKIPPED_NO_LIBS")
                        continue
                    tmp_apk = Path(tmp) / f"{len(results)}.apk"
                    tmp_apk.write_bytes(data)
                    try:
                        result = verify16k.analyze_apk(tmp_apk, set(abis or ()))
                    except (OSError, ValueError, RuntimeError, zipfile.BadZipFile) as e:
                        results.append({"name": label, "has_graded_libs": True,
                                        "ok": False, "graded_libs": (),
                                        "sha256": _sha256_bytes(data),
                                        "status": "graded", "libraries": (),
                                        "zipalign_ok": None})
                        lines.append(f"APK {label} FAIL_16K unreadable inner APK: {e}")
                        continue
                    errors = list(result["errors"])
                    zipalign_ok = None
                    if require_zipalign:
                        zipalign_ok, error = _zipalign_ok(tmp_apk, zipalign_bin)
                        if error:
                            errors.append(error)
                    graded_libs = tuple(l["name"] for l in result["libs"] if l["graded_16k"])
                    libraries = tuple({
                        "path": l["name"],
                        "sha256": l["elf"].get("sha256"),
                        "zip_data_offset": l["zip_data_offset"],
                        "elf_ok": l["elf"].get("elf_16k_ok"),
                        "relro_ok": l["elf"].get("relro_16k_tail_ok"),
                    } for l in result["libs"] if l["graded_16k"])
                    apk_ok = result["all_ok"] and not errors
                    results.append({"name": label, "has_graded_libs": True,
                                    "ok": apk_ok, "graded_libs": graded_libs,
                                    "sha256": result.get("apk_sha256") or _sha256_bytes(data),
                                    "status": "graded", "libraries": libraries,
                                    "zipalign_ok": zipalign_ok})
                    verdict = "PASS_16K" if apk_ok else "FAIL_16K"
                    lines.append(
                        f"APK {label} {verdict} graded_libs={','.join(graded_libs) or '-'} "
                        f"failing={result['failing_libs']} errors={errors}")
    return results, io_errors, lines


def main(argv) -> int:
    ap = argparse.ArgumentParser(description="16 KiB gate for bundletool APK splits (.apks)")
    ap.add_argument("apks", nargs="+", type=Path, metavar="APKS")
    ap.add_argument("--abi", default=None,
                    help="comma-separated ABI filter, e.g. arm64-v8a,x86_64 (default: all graded)")
    ap.add_argument("--require-lib", action="append", default=None, metavar="NAME",
                    help="require NAME (or ABI/NAME) in the graded-libs union (repeatable)")
    ap.add_argument("--forbid-lib", action="append", default=None, metavar="NAME",
                    help="forbid NAME (or ABI/NAME) in the graded-libs union (repeatable)")
    ap.add_argument("--require-zipalign", action="store_true",
                    help="also require `zipalign -c -P 16 -v 4` to pass per graded APK")
    ap.add_argument("--zipalign", default=None, help="path to zipalign (default: $ZIPALIGN or PATH)")
    ap.add_argument("--bundle", type=Path, default=None, metavar="FILE",
                    help="source .aab to SHA-256 into the inventory")
    ap.add_argument("--device-spec", type=Path, default=None, metavar="FILE",
                    help="device-spec JSON to record (path + SHA-256) in the inventory")
    ap.add_argument("--bundletool-version", default=None,
                    help="recorded in the inventory (default: $BUNDLETOOL_VERSION)")
    ap.add_argument("--bundletool-sha256", default=None,
                    help="recorded in the inventory (default: $BUNDLETOOL_SHA256)")
    ap.add_argument("--inventory-json", "--json-out", dest="inventory_json",
                    type=Path, default=None, metavar="PATH",
                    help="also write a JSON inventory of the graded splits here")
    args = ap.parse_args(argv[1:])
    abis = {a.strip() for a in args.abi.split(",") if a.strip()} if args.abi else set()
    required_libs = tuple(args.require_lib or ())
    forbidden_libs = tuple(args.forbid_lib or ())
    if args.abi is not None and (not abis or abis - GRADED_ABIS):
        print(f"error: select 64-bit ABIs from {sorted(GRADED_ABIS)}", file=sys.stderr)
        return 2
    try:  # fail on malformed requirement/forbid names before grading anything
        verify16k.required_paths(GRADED_ABIS, required_libs)
        verify16k.required_paths(GRADED_ABIS, forbidden_libs)
    except ValueError as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    zipalign_bin = args.zipalign or os.environ.get("ZIPALIGN") or shutil.which("zipalign")
    if args.require_zipalign and not zipalign_bin:
        print("error: --require-zipalign given but no zipalign binary found "
              "(set --zipalign or $ZIPALIGN)", file=sys.stderr)
        return 2
    bundle_sha256 = None
    if args.bundle is not None:
        try:
            bundle_sha256 = _sha256_file(args.bundle)
        except OSError as e:
            print(f"error: cannot read --bundle {args.bundle}: {e}", file=sys.stderr)
            return 2
    device_spec = None
    if args.device_spec is not None:
        try:
            device_spec = {"path": str(args.device_spec),
                           "sha256": _sha256_file(args.device_spec)}
        except OSError as e:
            print(f"error: cannot read --device-spec {args.device_spec}: {e}",
                  file=sys.stderr)
            return 2
    bundletool_version = args.bundletool_version or os.environ.get("BUNDLETOOL_VERSION")
    bundletool_sha256 = args.bundletool_sha256 or os.environ.get("BUNDLETOOL_SHA256")
    bundletool = ({"version": bundletool_version, "sha256": bundletool_sha256}
                  if bundletool_version or bundletool_sha256 else None)
    results, io_errors, lines = analyze_apks(args.apks, abis, zipalign_bin, args.require_zipalign)
    for line in lines:
        print(line)
    verdict = aggregate(results, required_libs, forbidden_libs)
    for e in verdict["errors"]:
        print(f"  ERROR: {e}")
    ok = verdict["verdict_ok"] and not io_errors
    print(f"VERDICT: {'PASS_16K_BUNDLE' if ok else 'FAIL_16K_BUNDLE'} "
          f"graded_apks={verdict['graded_apks']} skipped_apks={verdict['skipped_apks']} "
          f"failed={verdict['failed_apks']} missing_required={verdict['missing_required_libs']}")
    if args.inventory_json is not None:
        effective = dict(verdict)
        effective["verdict_ok"] = bool(verdict["verdict_ok"] and not io_errors)
        inventory = build_inventory(results, effective, bundletool=bundletool,
                                    device_spec=device_spec,
                                    bundle_sha256=bundle_sha256)
        try:
            out = Path(args.inventory_json)
            if str(out.parent):
                out.parent.mkdir(parents=True, exist_ok=True)
            out.write_text(json.dumps(inventory, sort_keys=True, indent=2) + "\n",
                           encoding="utf-8")
        except OSError as e:
            print(f"error: cannot write inventory {args.inventory_json}: {e}",
                  file=sys.stderr)
            return 2
    if io_errors:
        return 2
    return 0 if verdict["verdict_ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
