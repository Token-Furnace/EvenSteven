#!/usr/bin/env python3
"""Offline tests for verify-bundle-splits.py --inventory-json. Stdlib only.

Kept separate from test_verify_bundle_splits.py so the inventory slice
does not conflict with concurrent edits there. Inner APKs are synthetic
zips with minimal synthetic ELF64 libraries (as in
test_verify_bundle_splits.py); the "zipalign" binary is a fake exit-code
script (plumbing only, not real alignment).

Run from repo root:  python3 -m unittest discover -s scripts -p 'test_*.py'
"""

import contextlib
import hashlib
import importlib.util
import io
import json
import stat
import struct
import tempfile
import unittest
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent


def load(name, filename):
    spec = importlib.util.spec_from_file_location(name, HERE / filename)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


bundle = load("verifybundlesplitsinv", "verify-bundle-splits.py")

PT_LOAD, PF_R = 1, 4
EM_AARCH64 = 183


def elf64(machine, align=16384):
    buf = bytearray(64 + 56)
    buf[:4] = b"\x7fELF"
    buf[4], buf[5], buf[6] = 2, 1, 1
    struct.pack_into("<HHIQQQIHHHHHH", buf, 16, 3, machine, 1, 0, 64, 0, 0, 64, 56, 1, 0, 0, 0)
    struct.pack_into("<IIQQQQQQ", buf, 64, PT_LOAD, PF_R, 0, 0, 0, 0x4000, 0x4000, align)
    return bytes(buf).ljust(0x4000, b"\0")


GOOD_ARM = elf64(EM_AARCH64)
BAD_ARM_4K = elf64(EM_AARCH64, align=4096)


def apk_bytes(entries):
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for name, data in entries.items():
            zf.writestr(name, data)
    return out.getvalue()


CONFIG_APK = apk_bytes({"res/layout.xml": b"<xml/>", "classes.dex": b"dex\n000"})
GOOD_SPLIT = apk_bytes({"lib/arm64-v8a/libmsamr.so": GOOD_ARM,
                        "lib/arm64-v8a/libgojni.so": GOOD_ARM})


class TestInventoryJson(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)

    def _apks(self, name, inner_entries):
        path = self.root / name
        with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            zf.writestr("toc.pb", b"not an apk entry")
            for entry, data in inner_entries.items():
                zf.writestr(f"splits/{entry}", data)
        return path

    def _fake_zipalign(self, exit_code):
        path = self.root / f"fake-zipalign-{exit_code}"
        path.write_text(f"#!/bin/sh\nexit {exit_code}\n")
        path.chmod(path.stat().st_mode | stat.S_IXUSR)
        return path

    def _run(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = bundle.main(["prog", *args])
        return code, out.getvalue() + err.getvalue()

    def _inventory(self, path):
        return json.loads(Path(path).read_text(encoding="utf-8"))

    def test_inventory_json_records_graded_and_skipped_splits(self):
        apks = self._apks("good.apks", {"base-arm64_v8a.apk": GOOD_SPLIT,
                                        "base-en.apk": CONFIG_APK})
        bundle_file = self.root / "app-release.aab"
        bundle_file.write_bytes(b"fake aab bytes")
        spec_file = self.root / "device-spec.json"
        spec_file.write_bytes(b'{"supportedAbis": ["arm64-v8a"]}')
        inv = self.root / "split-inventory.json"
        code, out = self._run(
            "--require-zipalign", "--zipalign", str(self._fake_zipalign(0)),
            "--require-lib", "libmsamr.so", "--require-lib", "libgojni.so",
            "--bundle", str(bundle_file), "--device-spec", str(spec_file),
            "--bundletool-version", "1.18.3", "--bundletool-sha256", "deadbeef",
            "--inventory-json", str(inv), str(apks))
        self.assertEqual(code, 0, out)
        self.assertIn("VERDICT: PASS_16K_BUNDLE", out)
        data = self._inventory(inv)
        self.assertEqual(data["bundletool"],
                         {"version": "1.18.3", "sha256": "deadbeef"})
        self.assertEqual(data["bundle_sha256"],
                         hashlib.sha256(b"fake aab bytes").hexdigest())
        self.assertEqual(data["device_spec"]["sha256"],
                         hashlib.sha256(spec_file.read_bytes()).hexdigest())
        self.assertTrue(data["verdict_ok"])
        self.assertEqual(data["verdict"], "PASS_16K_BUNDLE")
        graded = next(a for a in data["apks"]
                      if a["name"].endswith("base-arm64_v8a.apk"))
        skipped = next(a for a in data["apks"]
                       if a["name"].endswith("base-en.apk"))
        self.assertEqual(graded["status"], "graded")
        self.assertEqual(graded["sha256"],
                         hashlib.sha256(GOOD_SPLIT).hexdigest())
        self.assertTrue(graded["zipalign_ok"])
        libs = {lib["path"]: lib for lib in graded["libraries"]}
        self.assertEqual(set(libs), {"lib/arm64-v8a/libmsamr.so",
                                     "lib/arm64-v8a/libgojni.so"})
        # Exact data offsets, recomputed independently from the ZIP local
        # headers (a +1 mutation in the verifier must fail here).
        expected_offsets = {}
        with zipfile.ZipFile(io.BytesIO(GOOD_SPLIT)) as zf:
            for info in zf.infolist():
                expected_offsets[info.filename] = (
                    info.header_offset + 30 + len(info.filename.encode())
                    + len(info.extra))
        for lib in libs.values():
            self.assertEqual(lib["sha256"],
                             hashlib.sha256(GOOD_ARM).hexdigest())
            self.assertEqual(lib["zip_data_offset"],
                             expected_offsets[lib["path"]])
            self.assertTrue(lib["elf_ok"])
            self.assertTrue(lib["relro_ok"])
        self.assertEqual(skipped["status"], "skipped_no_libs")
        self.assertEqual(skipped["libraries"], [])
        self.assertIsNone(skipped["zipalign_ok"])

    def test_inventory_json_honest_nulls_without_bundle_info(self):
        apks = self._apks("good.apks", {"base-arm64_v8a.apk": GOOD_SPLIT})
        inv = self.root / "split-inventory.json"
        code, out = self._run("--inventory-json", str(inv), str(apks))
        self.assertEqual(code, 0, out)
        data = self._inventory(inv)
        self.assertIsNone(data["bundletool"])
        self.assertIsNone(data["bundle_sha256"])
        self.assertIsNone(data["device_spec"])

    def test_inventory_json_still_written_and_fails_on_missing_lib(self):
        other = apk_bytes({"lib/arm64-v8a/libother.so": GOOD_ARM})
        apks = self._apks("other.apks", {"base-arm64_v8a.apk": other})
        inv = self.root / "split-inventory.json"
        code, out = self._run("--require-lib", "libmsamr.so",
                              "--inventory-json", str(inv), str(apks))
        self.assertEqual(code, 1, out)
        self.assertIn("VERDICT: FAIL_16K_BUNDLE", out)
        data = self._inventory(inv)
        self.assertFalse(data["verdict_ok"])
        self.assertEqual(data["missing_required_libs"], ["libmsamr.so"])

    def test_inventory_json_still_written_and_fails_on_4k(self):
        bad = apk_bytes({"lib/arm64-v8a/libmsamr.so": BAD_ARM_4K})
        apks = self._apks("bad4k.apks", {"base-arm64_v8a.apk": bad})
        inv = self.root / "split-inventory.json"
        code, out = self._run("--inventory-json", str(inv), str(apks))
        self.assertEqual(code, 1, out)
        data = self._inventory(inv)
        self.assertFalse(data["verdict_ok"])
        libs = data["apks"][0]["libraries"]
        self.assertEqual(len(libs), 1)
        self.assertFalse(libs[0]["elf_ok"])

    def test_inventory_json_missing_bundle_is_usage_error(self):
        apks = self._apks("good.apks", {"base-arm64_v8a.apk": GOOD_SPLIT})
        code, _ = self._run("--bundle", str(self.root / "missing.aab"),
                            "--inventory-json", str(self.root / "inv.json"),
                            str(apks))
        self.assertEqual(code, 2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
