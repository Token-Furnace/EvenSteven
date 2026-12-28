#!/usr/bin/env python3
"""Offline tests for verify-bundle-splits.py. Stdlib only; no network.

Run from repo root:  python3 -m unittest discover -s scripts -p 'test_*.py' -v
(or)                  python3 scripts/test_verify_bundle_splits.py

Coverage honesty: inner APKs are synthetic zips built in-test. The GOOD
libraries are minimal synthetic ELF64 images (one PT_LOAD, as in
test_verify_16k_apk.py), not real shipped libraries. Most inners are
deflated; the stored-entry tests additionally prove ZIP-placement
alignment both ways (misaligned stored offset fails, padded aligned
offset passes). The
"zipalign" binaries are fake exit-code scripts: they test only that the
--require-zipalign plumbing is wired, not real zipalign alignment (that
is verify-16k-apk.py's domain, exercised in CI with the SDK binary).
No real bundletool .apks fixture is used.
"""

import contextlib
import importlib.util
import io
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


bundle = load("verifybundlesplits", "verify-bundle-splits.py")

PT_LOAD, PF_R = 1, 4
EM_AARCH64, EM_X86_64 = 183, 62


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


PAGE16 = 16384


def stored_apk_bytes(entries, align16k):
    """Inner APK with ZIP_STORED entries. When align16k, pad each local
    extra field so the data offset lands on a 16 KiB boundary; otherwise
    leave the natural (misaligned) offset — the negative control."""
    out = io.BytesIO()
    offset = 0
    with zipfile.ZipFile(out, "w") as zf:
        for name, data in entries.items():
            info = zipfile.ZipInfo(name)
            info.compress_type = zipfile.ZIP_STORED
            if align16k:
                pad = (-(offset + 30 + len(name))) % PAGE16
                if pad < 4:
                    pad += PAGE16
                # One well-formed padding extra block (id 0x0000, size
                # pad-4); raw zero bytes would corrupt extra-field parsing.
                info.extra = struct.pack("<HH", 0x0000, pad - 4) + bytes(pad - 4)
            else:
                pad = 0
            zf.writestr(info, data)
            offset += 30 + len(name) + pad + len(data)
    return out.getvalue()


CONFIG_APK = apk_bytes({"res/layout.xml": b"<xml/>", "classes.dex": b"dex\n000"})
GOOD_SPLIT = apk_bytes({"lib/arm64-v8a/libmsamr.so": GOOD_ARM,
                        "lib/arm64-v8a/libgojni.so": GOOD_ARM})


class TestClassifyApkEntries(unittest.TestCase):
    def test_graded_64bit_paths(self):
        for names in (["lib/arm64-v8a/libx.so"],
                      ["lib/x86_64/libx.so"],
                      ["classes.dex", "lib/arm64-v8a/libx.so"]):
            with self.subTest(names=names):
                self.assertTrue(bundle.classify_apk_entries(names))

    def test_not_graded_paths(self):
        for names in ([], ["res/layout.xml"],
                      ["lib/armeabi-v7a/libx.so"],          # 32-bit: not graded
                      ["lib/x86/libx.so"],
                      ["jni/arm64-v8a/libx.so"],            # AAR layout, not APK
                      ["lib/arm64-v8a/libx.so.txt"],
                      ["lib/arm64-v8a/sub/libx.so"],        # not lib/<abi>/<name>
                      ["lib/arm64-v8a/"]):
            with self.subTest(names=names):
                self.assertFalse(bundle.classify_apk_entries(names))

    def test_abi_filter_scopes_classification(self):
        names = ["lib/arm64-v8a/libx.so"]
        self.assertFalse(bundle.classify_apk_entries(names, {"x86_64"}))
        self.assertTrue(bundle.classify_apk_entries(names, {"arm64-v8a"}))

    def test_graded_lib_basenames(self):
        names = ["lib/arm64-v8a/libmsamr.so", "lib/x86_64/libgojni.so",
                 "lib/armeabi-v7a/libmsamr.so", "classes.dex"]
        self.assertEqual(bundle.graded_lib_basenames(names),
                         {"libmsamr.so", "libgojni.so"})


def result(name, graded, ok, libs=()):
    return {"name": name, "has_graded_libs": graded, "ok": ok, "graded_libs": tuple(libs)}


class TestAggregate(unittest.TestCase):
    def test_empty_and_all_skipped_refuse_vacuous_pass(self):
        for results in ([], [result("cfg.apk", False, True)]):
            with self.subTest(results=results):
                v = bundle.aggregate(results)
                self.assertFalse(v["verdict_ok"])
                self.assertEqual(v["graded_apks"], 0)

    def test_graded_pass_plus_skipped_passes(self):
        v = bundle.aggregate([result("base.apk", True, True, ["lib/arm64-v8a/libx.so"]),
                              result("cfg.apk", False, True)])
        self.assertTrue(v["verdict_ok"], v)
        self.assertEqual((v["graded_apks"], v["skipped_apks"]), (1, 1))

    def test_one_graded_failure_fails_the_set(self):
        v = bundle.aggregate([result("good.apk", True, True), result("bad.apk", True, False)])
        self.assertFalse(v["verdict_ok"])
        self.assertEqual(v["failed_apks"], ["bad.apk"])

    def test_required_libs_match_union_by_basename_and_abi(self):
        graded = [result("a.apk", True, True, ["lib/arm64-v8a/libmsamr.so"]),
                  result("b.apk", True, True, ["lib/arm64-v8a/libgojni.so"])]
        self.assertTrue(bundle.aggregate(graded, ["libmsamr.so", "libgojni.so"])["verdict_ok"])
        self.assertTrue(bundle.aggregate(graded, ["arm64-v8a/libmsamr.so"])["verdict_ok"])
        v = bundle.aggregate(graded, ["libmsamr.so", "libmissing.so", "x86_64/libmsamr.so"])
        self.assertFalse(v["verdict_ok"])
        self.assertEqual(v["missing_required_libs"], ["libmissing.so", "x86_64/libmsamr.so"])

    def test_forbidden_lib_present_fails_and_absent_passes(self):
        graded = [result("a.apk", True, True, ["lib/arm64-v8a/libgojni.so",
                                                "lib/arm64-v8a/libx.so"])]
        v = bundle.aggregate(graded, [], ["libgojni.so"])
        self.assertFalse(v["verdict_ok"])
        self.assertEqual(v["forbidden_present"], ["lib/arm64-v8a/libgojni.so"])
        clean = [result("a.apk", True, True, ["lib/arm64-v8a/libx.so"])]
        v2 = bundle.aggregate(clean, [], ["libgojni.so"])
        self.assertTrue(v2["verdict_ok"], v2)
        self.assertEqual(v2["forbidden_present"], [])

    def test_forbidden_abi_qualified_matches_only_that_abi(self):
        graded = [result("a.apk", True, True, ["lib/arm64-v8a/libgojni.so"])]
        self.assertTrue(
            bundle.aggregate(graded, [], ["x86_64/libgojni.so"])["verdict_ok"])
        v = bundle.aggregate(graded, [], ["arm64-v8a/libgojni.so"])
        self.assertFalse(v["verdict_ok"])

    def test_required_libs_in_skipped_apk_do_not_count(self):
        v = bundle.aggregate([result("good.apk", True, True, ["lib/arm64-v8a/libgojni.so"]),
                              result("cfg.apk", False, True, ["lib/arm64-v8a/libmsamr.so"])],
                             ["libmsamr.so"])
        self.assertFalse(v["verdict_ok"])
        self.assertEqual(v["missing_required_libs"], ["libmsamr.so"])


class TmpDirCase(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)

    def _apks(self, name, inner_entries):
        """inner_entries: {entry_name: apk_bytes_or_raw_bytes} under splits/, plus toc.pb."""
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


class TestBundleCli(TmpDirCase):
    def test_good_graded_split_and_config_split_skip_passes(self):
        apks = self._apks("good.apks", {"base-arm64_v8a.apk": GOOD_SPLIT,
                                        "base-en.apk": CONFIG_APK})
        code, out = self._run("--require-lib", "libmsamr.so",
                              "--require-lib", "libgojni.so", str(apks))
        self.assertEqual(code, 0, out)
        self.assertIn("SKIPPED_NO_LIBS", out)
        self.assertIn("base-arm64_v8a.apk PASS_16K", out)
        self.assertIn("VERDICT: PASS_16K_BUNDLE", out)

    def test_dummy_bytes_in_graded_path_fail_not_skip(self):
        dummy = apk_bytes({"lib/x86_64/libgojni.so": b"not an ELF"})
        apks = self._apks("dummy.apks", {"base-x86_64.apk": dummy})
        code, out = self._run(str(apks))
        self.assertEqual(code, 1, out)
        self.assertIn("FAIL_16K", out)
        self.assertNotIn("SKIPPED_NO_LIBS", out)
        self.assertIn("VERDICT: FAIL_16K_BUNDLE", out)

    def test_4k_elf_fails(self):
        bad = apk_bytes({"lib/arm64-v8a/libmsamr.so": BAD_ARM_4K})
        apks = self._apks("bad4k.apks", {"base-arm64_v8a.apk": bad})
        code, out = self._run(str(apks))
        self.assertEqual(code, 1, out)
        self.assertIn("VERDICT: FAIL_16K_BUNDLE", out)

    def test_stored_zip_misaligned_good_elf_fails(self):
        # Good 16K ELF, but the ZIP_STORED data offset is not 16K-aligned:
        # placement must fail the graded split even though the ELF passes.
        bad = stored_apk_bytes({"lib/arm64-v8a/libmsamr.so": GOOD_ARM},
                               align16k=False)
        apks = self._apks("storedbad.apks", {"base-arm64_v8a.apk": bad})
        code, out = self._run(str(apks))
        self.assertEqual(code, 1, out)
        self.assertIn("FAIL_16K", out)
        self.assertIn("VERDICT: FAIL_16K_BUNDLE", out)

    def test_stored_zip_aligned_good_elf_passes(self):
        good = stored_apk_bytes({"lib/arm64-v8a/libmsamr.so": GOOD_ARM,
                                 "lib/arm64-v8a/libgojni.so": GOOD_ARM},
                                align16k=True)
        apks = self._apks("storedgood.apks", {"base-arm64_v8a.apk": good})
        code, out = self._run("--require-lib", "arm64-v8a/libmsamr.so",
                              "--require-lib", "arm64-v8a/libgojni.so",
                              str(apks))
        self.assertEqual(code, 0, out)
        self.assertIn("VERDICT: PASS_16K_BUNDLE", out)

    def test_only_no_lib_splits_refuses_vacuous_pass(self):
        apks = self._apks("cfg.apks", {"base-en.apk": CONFIG_APK})
        code, out = self._run(str(apks))
        self.assertEqual(code, 1, out)
        self.assertIn("SKIPPED_NO_LIBS", out)
        self.assertIn("VERDICT: FAIL_16K_BUNDLE", out)

    def test_32bit_only_split_is_skipped_not_graded(self):
        apk32 = apk_bytes({"lib/armeabi-v7a/libmsamr.so": b"not an ELF"})
        apks = self._apks("arm32.apks", {"base-armeabi_v7a.apk": apk32})
        code, out = self._run(str(apks))
        self.assertEqual(code, 1, out)  # fails only because nothing graded remains
        self.assertIn("SKIPPED_NO_LIBS", out)

    def test_missing_required_lib_fails_despite_good_split(self):
        other = apk_bytes({"lib/arm64-v8a/libother.so": GOOD_ARM})
        apks = self._apks("other.apks", {"base-arm64_v8a.apk": other})
        code, out = self._run("--require-lib", "libmsamr.so", str(apks))
        self.assertEqual(code, 1, out)
        self.assertIn("missing_required=['libmsamr.so']", out)

    def test_abi_qualified_required_lib(self):
        apks = self._apks("good.apks", {"base-arm64_v8a.apk": GOOD_SPLIT})
        code, out = self._run("--require-lib", "arm64-v8a/libmsamr.so", str(apks))
        self.assertEqual(code, 0, out)
        code, out = self._run("--require-lib", "x86_64/libmsamr.so", str(apks))
        self.assertEqual(code, 1, out)

    def test_corrupt_inner_apk_fails(self):
        apks = self._apks("corrupt.apks", {"base-arm64_v8a.apk": b"not a zip"})
        code, out = self._run(str(apks))
        self.assertEqual(code, 1, out)
        self.assertIn("FAIL_16K", out)

    def test_multiple_apks_files_aggregate_together(self):
        first = self._apks("one.apks", {"base-en.apk": CONFIG_APK})
        second = self._apks("two.apks", {"base-arm64_v8a.apk": GOOD_SPLIT})
        code, out = self._run(str(first), str(second))
        self.assertEqual(code, 0, out)

    def test_abi_filter_can_skip_everything_and_fail(self):
        apks = self._apks("arm.apks", {"base-arm64_v8a.apk": GOOD_SPLIT})
        code, out = self._run("--abi", "x86_64", str(apks))
        self.assertEqual(code, 1, out)
        self.assertIn("SKIPPED_NO_LIBS", out)

    def test_zipalign_plumbing_only_fake_binary(self):
        # PLUMBING ONLY: fake scripts prove --require-zipalign is honoured;
        # real alignment is verify-16k-apk.py's job with the SDK binary.
        apks = self._apks("good.apks", {"base-arm64_v8a.apk": GOOD_SPLIT})
        code, out = self._run("--require-zipalign", "--zipalign",
                              str(self._fake_zipalign(0)), str(apks))
        self.assertEqual(code, 0, out)
        code, out = self._run("--require-zipalign", "--zipalign",
                              str(self._fake_zipalign(1)), str(apks))
        self.assertEqual(code, 1, out)
        self.assertIn("zipalign -c -P 16 -v 4 failed", out)

    def test_missing_and_unreadable_apks_are_usage_errors(self):
        code, _ = self._run(str(self.root / "missing.apks"))
        self.assertEqual(code, 2)
        bad = self.root / "bad.apks"
        bad.write_bytes(b"not a zip")
        code, out = self._run(str(bad))
        self.assertEqual(code, 2, out)

    def test_invalid_flags_are_usage_errors(self):
        apks = self._apks("good.apks", {"base-arm64_v8a.apk": GOOD_SPLIT})
        for extra in (["--abi", "armeabi-v7a"], ["--require-lib", "libx"],
                      ["--require-lib", "subdir/libx.so"]):
            with self.subTest(extra=extra):
                code, _ = self._run(*extra, str(apks))
                self.assertEqual(code, 2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
