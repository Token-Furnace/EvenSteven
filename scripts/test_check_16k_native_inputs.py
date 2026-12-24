#!/usr/bin/env python3
"""Offline tests for check-16k-native-inputs.py and verify-pin-manifest.py.

Run from repo root:  python3 -m unittest discover -s scripts -p 'test_*.py' -v
Stdlib only; synthetic ELF/AAR/APK fixtures built in temp dirs.
"""

from unittest.mock import patch
import hashlib
import io
import subprocess
import importlib.util
import json
import struct
import tempfile
import unittest
import warnings
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent


def load(name, filename):
    spec = importlib.util.spec_from_file_location(name, HERE / filename)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


checker = load("check16k", "check-16k-native-inputs.py")
pinmod = load("pinmanifest", "verify-pin-manifest.py")
verifyapk = load("verify16k", "verify-16k-apk.py")

PT_LOAD, PF_R, PF_W = 1, 4, 2
EM_AARCH64, EM_X86_64 = 183, 62
PAGE16 = 16384


def elf64(machine, align=16384, vaddr=0, offset=0, memsz=0x4000):
    buf = bytearray(64 + 56)
    buf[:4] = b"\x7fELF"
    buf[4], buf[5], buf[6] = 2, 1, 1
    struct.pack_into("<HHIQQQIHHHHHH", buf, 16, 3, machine, 1, 0, 64, 0, 0, 64, 56, 1, 0, 0, 0)
    struct.pack_into("<IIQQQQQQ", buf, 64, PT_LOAD, PF_R, offset, vaddr, vaddr, memsz, memsz, align)
    return bytes(buf).ljust(offset + memsz, b"\0")


GOOD_ARM = elf64(EM_AARCH64)
BAD_ARM_4K = elf64(EM_AARCH64, align=4096)
GOOD_X86 = elf64(EM_X86_64)


class TmpDirCase(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)

    def tearDown(self):
        self._tmp.cleanup()


class TestNativeInputChecker(TmpDirCase):
    def _aar(self, name, entries):
        p = self.root / name
        with zipfile.ZipFile(p, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            for entry, data in entries.items():
                zf.writestr(entry, data)
        return p

    def test_aar_positive(self):
        aar = self._aar("good.aar", {"jni/arm64-v8a/libgojni.so": GOOD_ARM,
                                     "jni/armeabi-v7a/libgojni.so": GOOD_ARM})
        r = checker.analyze([aar], {"arm64-v8a"})
        self.assertTrue(r["all_ok"], r)

    def test_aar_negative_4k_gojni(self):
        aar = self._aar("bad.aar", {"jni/arm64-v8a/libgojni.so": BAD_ARM_4K})
        r = checker.analyze([aar], {"arm64-v8a"})
        self.assertFalse(r["all_ok"])
        self.assertEqual(r["failing_libs"], [f"{aar}!jni/arm64-v8a/libgojni.so"])

    def test_jnilibs_dir_negative_and_positive(self):
        d = self.root / "jniLibs" / "arm64-v8a"
        d.mkdir(parents=True)
        (d / "libmsamr.so").write_bytes(BAD_ARM_4K)
        r = checker.analyze([self.root / "jniLibs"], set())
        self.assertFalse(r["all_ok"])
        (d / "libmsamr.so").write_bytes(GOOD_ARM)
        r = checker.analyze([self.root / "jniLibs"], set())
        self.assertTrue(r["all_ok"], r)

    def test_abi_filter_scopes_grading(self):
        aar = self._aar("mixed.aar", {"jni/arm64-v8a/libgood.so": GOOD_ARM,
                                      "jni/x86_64/libgojni.so": elf64(EM_X86_64, align=4096)})
        scoped = checker.analyze([aar], {"arm64-v8a"})
        self.assertTrue(scoped["all_ok"], scoped)
        unscoped = checker.analyze([aar], set())
        self.assertFalse(unscoped["all_ok"])

    def test_absent_requested_abi_fails_closed(self):
        aar = self._aar("arm.aar", {"jni/arm64-v8a/libx.so": GOOD_ARM})
        r = checker.analyze([aar], {"x86_64"})
        self.assertFalse(r["all_ok"])
        self.assertTrue(any("no graded" in e for e in r["errors"]))

    def test_no_64bit_inputs_refuses_vacuous_pass(self):
        jar = self.root / "nothing.jar"
        with zipfile.ZipFile(jar, "w") as zf:
            zf.writestr("classes.txt", "x")
        r = checker.analyze([jar], set())
        self.assertFalse(r["all_ok"])

    def test_corrupt_aar_fails(self):
        p = self.root / "corrupt.aar"
        p.write_bytes(b"not a zip")
        r = checker.analyze([p], {"arm64-v8a"})
        self.assertFalse(r["all_ok"])
        self.assertTrue(r["errors"])


    def test_forbid_lib_present_fails_both_gates(self):
        abi = "arm64-v8a"
        apk = self._aar("app.apk", {f"lib/{abi}/libgojni.so": GOOD_ARM,
                                    f"lib/{abi}/libx.so": GOOD_ARM})
        for result in (checker.analyze([apk], {abi}, (), ("libgojni.so",)),
                       verifyapk.analyze_apk(apk, {abi}, (), ("libgojni.so",))):
            self.assertFalse(result["all_ok"], result)
            self.assertEqual(result["forbidden_present"], [f"lib/{abi}/libgojni.so"])

    def test_forbid_lib_absent_passes_both_gates(self):
        abi = "arm64-v8a"
        apk = self._aar("app.apk", {f"lib/{abi}/libx.so": GOOD_ARM})
        for result in (checker.analyze([apk], {abi}, (), ("libgojni.so",)),
                       verifyapk.analyze_apk(apk, {abi}, (), ("libgojni.so",))):
            self.assertTrue(result["all_ok"], result)
            self.assertEqual(result["forbidden_present"], [])

    def test_forbid_invalid_name_raises(self):
        with self.assertRaises(ValueError):
            checker.analyze([], {"arm64-v8a"}, (), ("bad.exe",))

    def test_both_gates_require_the_two_native_dependencies(self):
        abi = "arm64-v8a"
        required = ("libgojni.so", "libmsamr.so")
        for missing in (None, *required):
            with self.subTest(missing=missing):
                libs = {f"lib/{abi}/{name}": GOOD_ARM for name in (*required, "libother.so")
                        if name != missing}
                # An x86 copy cannot stand in for a missing ARM library.
                libs["lib/x86_64/libgojni.so"] = GOOD_X86
                apk = self._aar("app.apk", libs)
                for result in (checker.analyze([apk], {abi}, required),
                               verifyapk.analyze_apk(apk, {abi}, required)):
                    self.assertEqual(result["all_ok"], missing is None)
                    self.assertEqual(result["missing_required_libs"],
                                     [f"lib/{abi}/{missing}"] if missing else [])

    def test_aar_and_jnilibs_combined_per_abi(self):
        required = ("libgojni.so", "arm64-v8a/libmsamr.so")
        abis = {"arm64-v8a", "x86_64"}
        aar = self._aar("bridge.aar", {"jni/arm64-v8a/libgojni.so": GOOD_ARM,
                                       "jni/x86_64/libgojni.so": GOOD_X86,
                                       "assets/arm64-v8a/libmsamr.so": GOOD_ARM})
        self.assertFalse(checker.analyze([aar], abis, required)["all_ok"])
        root = self.root / "jniLibs"
        (root / "arm64-v8a").mkdir(parents=True)
        (root / "arm64-v8a/libmsamr.so").write_bytes(GOOD_ARM)
        self.assertTrue(checker.analyze([aar, root], abis, required)["all_ok"])

    def test_unsupported_loose_machine_cannot_hide_next_to_arm64(self):
        good = self.root / "libgood.so"
        good.write_bytes(GOOD_ARM)
        bad = self.root / "libunknown.so"
        for machine in (243, 0, 40):  # RISC-V, EM_NONE, 32-bit ARM in an ELF64 header
            bad.write_bytes(elf64(machine))
            for paths in ([self.root], [good, bad]):
                for abis in (set(), {"arm64-v8a"}):
                    with self.subTest(machine=machine, paths=paths, abis=abis):
                        result = checker.analyze(paths, abis)
                        self.assertFalse(result["all_ok"])
                        self.assertEqual(result["failing_libs"], [str(bad)])
                        self.assertIn(f"unsupported ELF64 machine {machine}", result["errors"][0])
        self.assertEqual(checker.main(["prog", str(self.root)]), 1)

    def test_loose_elf32_uses_its_own_machine_table(self):
        (self.root / "libgood.so").write_bytes(GOOD_ARM)
        other = self.root / "libother.so"
        for machine, accepted in ((3, True), (40, True), (183, False), (243, False)):
            header = struct.pack("<16sHHIIIIIHHHHHH", b"\x7fELF\x01\x01\x01",
                                 3, machine, 1, 0, 0, 0, 0, 52, 0, 0, 0, 0, 0)
            other.write_bytes(header)
            with self.subTest(machine=machine):
                result = checker.analyze([self.root], {"arm64-v8a"})
                self.assertEqual(result["all_ok"], accepted)

    def test_unscoped_parse_error_fails_even_with_valid_arm64(self):
        good = self.root / "libgood.so"
        good.write_bytes(GOOD_ARM)
        bad = self.root / "libbad.so"
        for data in (b"not an ELF", GOOD_ARM[:16], GOOD_X86[:64]):
            bad.write_bytes(data)
            for paths in ([self.root], [good, bad]):
                for abis in (set(), {"arm64-v8a"}):
                    with self.subTest(size=len(data), paths=paths, abis=abis):
                        result = checker.analyze(paths, abis)
                        self.assertFalse(result["all_ok"])
                        self.assertIn(str(bad), result["failing_libs"])
        self.assertEqual(checker.main(["prog", str(self.root)]), 1)

    def test_explicitly_excluded_abi_stays_out_of_scope(self):
        (self.root / "libgood.so").write_bytes(GOOD_ARM)
        excluded = self.root / "x86_64"
        excluded.mkdir()
        (excluded / "libbad.so").write_bytes(b"not an ELF")
        self.assertTrue(checker.analyze([self.root], {"arm64-v8a"})["all_ok"])
        self.assertFalse(checker.analyze([self.root], set())["all_ok"])

    def test_invalid_native_entry_cannot_hide_next_to_a_good_library(self):
        for data in (GOOD_X86, b"not an ELF", GOOD_ARM[:64], GOOD_ARM[:-1]):
            with self.subTest(size=len(data)):
                apk = self._aar("app.apk", {"lib/arm64-v8a/libother.so": GOOD_ARM,
                                            "lib/arm64-v8a/libgojni.so": data})
                for result in (checker.analyze([apk], {"arm64-v8a"}),
                               verifyapk.analyze_apk(apk, {"arm64-v8a"})):
                    self.assertFalse(result["all_ok"])

    def test_duplicate_native_entries_are_ambiguous(self):
        for filename, root in (("app.apk", "lib"), ("bridge.aar", "jni")):
            entry = f"{root}/arm64-v8a/libgojni.so"
            archive = self._aar(filename, {entry: GOOD_ARM})
            with warnings.catch_warnings(), zipfile.ZipFile(archive, "a") as z:
                warnings.simplefilter("ignore", UserWarning)
                z.writestr(entry, GOOD_ARM)
            self.assertFalse(checker.analyze([archive], {"arm64-v8a"})["all_ok"])
            if root == "lib":
                r = verifyapk.analyze_apk(archive, {"arm64-v8a"})
                self.assertFalse(r["all_ok"])
                self.assertEqual(r["duplicate_libs"], [entry])

    def test_invalid_library_requirement_is_rejected(self):
        for spec in ("lib/foo.so", "subdir/libx.so", "../libx.so", "libx", "x86_64/libx.so"):
            with self.subTest(spec=spec), self.assertRaises(ValueError):
                verifyapk.required_paths({"arm64-v8a"}, [spec])


class TestZipAlignedApkWith4kElf(TmpDirCase):
    def _aligned_apk(self, name, entries):
        p = self.root / name
        offset = 0
        with zipfile.ZipFile(p, "w") as zf:
            for entry, data in entries.items():
                info = zipfile.ZipInfo(entry)
                info.compress_type = zipfile.ZIP_STORED
                # Pad the local extra field so the data offset lands on 16 KiB.
                pad = (-(offset + 30 + len(entry))) % PAGE16
                info.extra = b"\x00" * pad
                zf.writestr(info, data)
                offset += 30 + len(entry) + pad + len(data)
        return p

    def test_zip_aligned_but_elf_4k_fails_final_gate(self):
        apk = self._aligned_apk("aligned-bad.apk", {"lib/arm64-v8a/libbad.so": BAD_ARM_4K})
        r = verifyapk.analyze_apk(apk, {"arm64-v8a"})
        lib = r["libs"][0]
        self.assertTrue(lib["zip_align_16k"], lib)          # ZIP placement is fine...
        self.assertFalse(lib["elf"]["elf_16k_ok"])          # ...but the ELF is 4 KiB
        self.assertFalse(r["all_ok"])
        self.assertEqual(r["failing_libs"], ["lib/arm64-v8a/libbad.so"])
        # The pre-compilation checker must reject the same bytes as an input too.
        c = checker.analyze([apk], {"arm64-v8a"})
        self.assertFalse(c["all_ok"])

    def test_zip_aligned_and_elf_16k_passes(self):
        apk = self._aligned_apk("aligned-good.apk", {"lib/arm64-v8a/libgood.so": GOOD_ARM})
        r = verifyapk.analyze_apk(apk, {"arm64-v8a"})
        self.assertTrue(r["libs"][0]["zip_align_16k"])
        self.assertTrue(r["all_ok"], r)


class TestPinManifest(TmpDirCase):
    def _tree_and_manifest(self):
        tree = self.root / "tree"
        (tree / "src").mkdir(parents=True)
        (tree / "CMakeLists.txt").write_text("cmake\n")
        (tree / "src" / "a.c").write_text("int a;\n")
        files = {}
        for rel in ("CMakeLists.txt", "src/a.c"):
            files[rel] = hashlib.sha256((tree / rel).read_bytes()).hexdigest()
        manifest = self.root / "pins.json"
        manifest.write_text(json.dumps({"pin": "deadbeef", "files": files}))
        return tree, manifest

    def test_symlinks_to_identical_bytes_fail(self):
        tree, manifest = self._tree_and_manifest()
        for rel in ("src/a.c", "CMakeLists.txt", "src", "."):
            with self.subTest(rel=rel):
                path = tree / rel
                backup = self.root / "outside"
                path.rename(backup)
                try:
                    path.symlink_to(backup)
                    errors = pinmod.verify_manifest(manifest, tree)
                    self.assertTrue(any("symlink" in e for e in errors), errors)
                finally:
                    path.unlink()
                    backup.rename(path)

    def test_extra_dangling_link_fails(self):
        tree, manifest = self._tree_and_manifest()
        (tree / "src" / "unused").symlink_to("missing")
        self.assertTrue(pinmod.verify_manifest(manifest, tree))

    def test_outside_manifest_path_fails(self):
        tree, manifest = self._tree_and_manifest()
        manifest.write_text(json.dumps({"files": {"../outside": "0" * 64}}))
        self.assertTrue(any("invalid path" in e for e in pinmod.verify_manifest(manifest, tree)))

    def test_exact_tree_passes(self):
        tree, manifest = self._tree_and_manifest()
        self.assertEqual(pinmod.verify_manifest(manifest, tree), [])

    def test_tampered_file_fails(self):
        tree, manifest = self._tree_and_manifest()
        (tree / "src" / "a.c").write_text("int pwned;\n")
        errors = pinmod.verify_manifest(manifest, tree)
        self.assertTrue(any("mismatch" in e for e in errors), errors)

    def test_unknown_extra_file_fails_closed(self):
        tree, manifest = self._tree_and_manifest()
        (tree / "src" / "evil.c").write_text("int x;\n")
        errors = pinmod.verify_manifest(manifest, tree)
        self.assertTrue(any("unexpected" in e for e in errors), errors)

    def test_missing_file_fails(self):
        tree, manifest = self._tree_and_manifest()
        (tree / "src" / "a.c").unlink()
        errors = pinmod.verify_manifest(manifest, tree)
        self.assertTrue(any("missing" in e for e in errors), errors)

    def test_uncovered_root_entries_ignored(self):
        # Scope boundary: build dirs / VCS metadata outside covered prefixes
        # (e.g. a build/ dir in an extracted archive) do not affect the proof.
        tree, manifest = self._tree_and_manifest()
        (tree / "build").mkdir()
        (tree / "build" / "out.o").write_text("obj")
        self.assertEqual(pinmod.verify_manifest(manifest, tree), [])


class TestGomobileVersionPin(TmpDirCase):
    PIN = "v0.0.0-20261202152028-1141fba19917"

    def test_pinned_output_passes(self):
        self.assertEqual(pinmod.check_gomobile_version(self.PIN, f"gomobile version {self.PIN}\n"), [])

    def test_other_version_fails(self):
        errors = pinmod.check_gomobile_version(self.PIN, "gomobile version v0.0.0-20240101000000-aaaaaaaaaaaa")
        self.assertTrue(errors)

    def test_garbage_fails_closed(self):
        self.assertTrue(pinmod.check_gomobile_version(self.PIN, "gomobile: command not found"))


class ExitCodeTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.apk = Path(tmp.name) / "fixture.apk"
        with zipfile.ZipFile(self.apk, "w", zipfile.ZIP_DEFLATED) as z:
            z.writestr("lib/arm64-v8a/libgojni.so", elf64(EM_AARCH64))

    def test_missing_required_member_is_policy_failure(self):
        for tool in (checker, verifyapk):
            with self.subTest(tool=tool.__name__):
                self.assertEqual(tool.main(["prog", "--require-lib", "libmsamr.so", str(self.apk)]), 1)

    def test_zipalign_rejection_is_policy_failure(self):
        with patch.object(verifyapk, "run_zipalign") as run:
            run.return_value.returncode = 1
            self.assertEqual(verifyapk.main(["prog", "--require-zipalign", "--zipalign", "zipalign", str(self.apk)]), 1)

    def test_zipalign_timeout_is_io_error(self):
        with patch.object(verifyapk.subprocess, "run", side_effect=subprocess.TimeoutExpired("zipalign", 120)), \
                patch("sys.stderr", new_callable=io.StringIO) as stderr:
            code = verifyapk.main(["prog", "--require-zipalign", "--zipalign", "zipalign", str(self.apk)])
        self.assertEqual(code, 2)
        self.assertIn("timed out", stderr.getvalue())
        self.assertNotIn("Traceback", stderr.getvalue())

    def test_missing_executable_is_io_error(self):
        self.assertEqual(verifyapk.main(["prog", "--require-zipalign", "--zipalign",
                                         str(self.apk.parent / "missing"), str(self.apk)]), 2)

    def test_unreadable_input_is_io_error(self):
        self.assertEqual(checker.main(["prog", str(self.apk), str(self.apk.parent / "missing.apk")]), 2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
