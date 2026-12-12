#!/usr/bin/env python3
"""Offline tests for verify-16k-apk.py. Stdlib only; no network, no APK fixtures.

Run from repo root:  python3 -m unittest scripts.test_verify_16k_apk -v
(or)                  python3 scripts/test_verify_16k_apk.py
"""

import hashlib
import importlib.util
import struct
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "verify-16k-apk.py"
spec = importlib.util.spec_from_file_location("verify16k", SCRIPT)
verify16k = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify16k)

PT_LOAD, PT_GNU_RELRO, PF_R, PF_W = 1, 0x6474E552, 4, 2
EM_AARCH64, EM_X86_64, EM_ARM = 183, 62, 40


def elf64(machine, segments):
    """Build a minimal ELF64-LE image. segments: (p_type, flags, offset, vaddr, filesz, memsz, align)."""
    phnum = len(segments)
    e_phoff = 64
    buf = bytearray(e_phoff + 56 * phnum)
    buf[:4] = b"\x7fELF"
    buf[4], buf[5], buf[6] = 2, 1, 1
    struct.pack_into("<HHIQQQIHHHHHH", buf, 16, 3, machine, 1, 0, e_phoff, 0, 0, 64, 56, phnum, 0, 0, 0)
    for i, (p_type, flags, off, vaddr, filesz, memsz, align) in enumerate(segments):
        struct.pack_into("<IIQQQQQQ", buf, e_phoff + i * 56,
                         p_type, flags, off, vaddr, vaddr, filesz, memsz, align)
    end = max((off + size for typ, _, off, _, size, _, _ in segments if typ == PT_LOAD), default=0)
    return bytes(buf).ljust(end, b"\0")


def elf32(machine, segments):
    phnum = len(segments)
    e_phoff = 52
    buf = bytearray(e_phoff + 32 * phnum)
    buf[:4] = b"\x7fELF"
    buf[4], buf[5], buf[6] = 1, 1, 1
    struct.pack_into("<HHI", buf, 16, 3, machine, 1)
    struct.pack_into("<I", buf, 28, e_phoff)
    struct.pack_into("<HH", buf, 42, 32, phnum)
    for i, (p_type, flags, off, vaddr, filesz, memsz, align) in enumerate(segments):
        struct.pack_into("<IIIIIIII", buf, e_phoff + i * 32,
                         p_type, off, vaddr, vaddr, filesz, memsz, flags, align)
    return bytes(buf)


def grade(data):
    return verify16k.parse_elf(data + b"\0" * 64, hashlib.sha256(data).hexdigest(), len(data))


class TestPtLoad(unittest.TestCase):
    def test_partial_program_header_table_is_not_a_pass(self):
        data = bytearray(elf64(EM_AARCH64, [(PT_LOAD, PF_R, 0, 0, 120, 120, 16384)]))
        struct.pack_into("<H", data, 56, 2)  # second header missing
        self.assertIn("error", grade(data))
        struct.pack_into("<H", data, 54, 0)
        self.assertIn("error", grade(data))
        self.assertIn("error", grade(elf32(EM_ARM, [(PT_LOAD, 0, 0, 0, 0, PF_R, 4096)])[:52]))

    def test_alignment_must_be_power_of_two_and_fully_congruent(self):
        for align, vaddr in ((24576, 0), (65536, 16384)):
            with self.subTest(align=align):
                data = elf64(EM_AARCH64, [(PT_LOAD, PF_R, 0, vaddr, 0x1000, 0x1000, align)])
                self.assertFalse(grade(data)["elf_16k_ok"])

    def test_4k_align_fails(self):
        r = grade(elf64(EM_AARCH64, [(PT_LOAD, PF_R, 0, 0, 0x1000, 0x1000, 4096)]))
        self.assertTrue(r["graded_16k"])
        self.assertFalse(r["elf_16k_ok"])

    def test_16k_congruent_passes(self):
        r = grade(elf64(EM_X86_64, [
            (PT_LOAD, PF_R, 0, 0, 0x4000, 0x4000, 16384),
            (PT_LOAD, PF_R | PF_W, 0x4000, 0x4000, 0x1000, 0x1000, 16384),
        ]))
        self.assertTrue(r["elf_16k_ok"])
        self.assertEqual(r["max_pt_load_align"], 16384)

    def test_16k_but_incongruent_fails(self):
        r = grade(elf64(EM_AARCH64, [(PT_LOAD, PF_R, 0, 0x1000, 0x1000, 0x1000, 16384)]))
        self.assertFalse(r["elf_16k_ok"])
        self.assertFalse(r["pt_load"][0]["congruent_16k"])

    def test_no_loads_fails(self):
        r = grade(elf64(EM_AARCH64, []))
        self.assertFalse(r["elf_16k_ok"])

    def test_elf32_reported_not_graded(self):
        r = grade(elf32(EM_ARM, [(PT_LOAD, PF_R, 0, 0, 0x1000, 0x1000, 4096)]))
        self.assertFalse(r["graded_16k"])
        self.assertIsNone(r["elf_16k_ok"])


class TestRelroTail(unittest.TestCase):
    def test_relro_tail_overlap_fails(self):
        # RELRO ends at 0x3800 -> rounds to 0x4000, inside writable LOAD [0x3000, 0x5000)
        r = grade(elf64(EM_AARCH64, [
            (PT_LOAD, PF_R, 0, 0, 0x3000, 0x3000, 16384),
            (PT_LOAD, PF_R | PF_W, 0x3000, 0x3000, 0x2000, 0x2000, 16384),
            (PT_GNU_RELRO, PF_R, 0, 0, 0, 0x3800, 1),
        ]))
        self.assertFalse(r["relro_16k_tail_ok"])
        self.assertFalse(r["elf_16k_ok"])

    def test_relro_tail_clear_passes(self):
        # RELRO ends at 0x3800 -> rounds to 0x4000; writable LOAD starts at 0x4000: no overlap
        r = grade(elf64(EM_AARCH64, [
            (PT_LOAD, PF_R, 0, 0, 0x4000, 0x4000, 16384),
            (PT_LOAD, PF_R | PF_W, 0x4000, 0x4000, 0x1000, 0x1000, 16384),
            (PT_GNU_RELRO, PF_R, 0, 0, 0, 0x3800, 1),
        ]))
        self.assertTrue(r["relro_16k_tail_ok"])
        self.assertTrue(r["elf_16k_ok"])


class TestApkAnalysis(unittest.TestCase):
    def _apk(self, libs):
        tmp = tempfile.NamedTemporaryFile(suffix=".apk", delete=False)
        tmp.close()
        with zipfile.ZipFile(tmp.name, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            for name, data in libs.items():
                zf.writestr(name, data)
        self.addCleanup(lambda: Path(tmp.name).unlink(missing_ok=True))
        return Path(tmp.name)

    def test_per_abi_filter_and_failing_lib(self):
        good = elf64(EM_X86_64, [(PT_LOAD, PF_R, 0, 0, 0x4000, 0x4000, 16384)])
        bad = elf64(EM_AARCH64, [(PT_LOAD, PF_R, 0, 0, 0x1000, 0x1000, 4096)])
        apk = self._apk({"lib/arm64-v8a/libmsamr.so": bad,
                         "lib/arm64-v8a/libother.so": elf64(EM_AARCH64, [(PT_LOAD, PF_R, 0, 0, 0x4000, 0x4000, 16384)]),
                         "lib/x86_64/libgojni.so": good})
        arm = verify16k.analyze_apk(apk, {"arm64-v8a"})
        self.assertFalse(arm["all_ok"])
        self.assertEqual(arm["failing_libs"], ["lib/arm64-v8a/libmsamr.so"])
        x86 = verify16k.analyze_apk(apk, {"x86_64"})
        self.assertTrue(x86["all_ok"])
        self.assertTrue(x86["verdict_ok"] if "verdict_ok" in x86 else x86["all_ok"])

    def test_absent_requested_abi_is_error(self):
        apk = self._apk({"lib/arm64-v8a/libx.so": elf64(EM_AARCH64, [(PT_LOAD, PF_R, 0, 0, 0x4000, 0x4000, 16384)])})
        r = verify16k.analyze_apk(apk, {"x86_64"})
        self.assertFalse(r["all_ok"])
        self.assertTrue(any("absent" in e for e in r["errors"]))

    def test_exit_codes_via_main(self):
        good = elf64(EM_AARCH64, [(PT_LOAD, PF_R, 0, 0, 0x4000, 0x4000, 16384)])
        apk = self._apk({"lib/arm64-v8a/libx.so": good})
        self.assertEqual(verify16k.main(["prog", str(apk)]), 0)
        self.assertEqual(verify16k.main(["prog", "--abi", "x86_64", str(apk)]), 2)
        self.assertEqual(verify16k.main(["prog", str(apk.with_suffix(".missing"))]), 2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
