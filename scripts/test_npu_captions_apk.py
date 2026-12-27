#!/usr/bin/env python3
"""Hermetic tests for scripts/check_npu_captions_apk.py (issue #834 release wiring).

Synthetic APKs only (zipfile): the checker reads zip entries, so fake bytes
are the input it consumes. The pins come from a --pins file whose hashes are
computed from the fake bytes, so the pinned-hash checks are exercised without
the real Qualcomm files. Every rule family gets its own negative, the clean
on/off APKs their positive, and bad input its nonzero exit.

Run from repo root:  python3 -m unittest discover -s scripts -p 'test_*.py'
(or)                  python3 scripts/test_npu_captions_apk.py
"""

import hashlib
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "check_npu_captions_apk.py"

LIBQNN = ("libQnnHtp.so", "libQnnSystem.so", "libQnnHtpV79Skel.so", "libQnnHtpV79Stub.so")
SHERPA = "libsherpa-onnx-jni.so"
ARM64 = "arm64-v8a"

LICENCES = (
    "assets/licenses/OPENMDW-1.1.txt",
    "assets/licenses/nemotron-NOTICE.txt",
    "assets/licenses/nemotron-en-NOTICE.txt",
    "assets/licenses/sherpa-onnx-APACHE-2.0.txt",
    "assets/licenses/qnn-runtime-NOTICE.txt",
    "assets/licenses/qnn-NOTICE-full.txt",
    "assets/licenses/onnxruntime-MIT.txt",
    "assets/licenses/nvidia-open-model-2025-10-24.txt",
)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def on_entries(lib_bytes=None):
    """A compliant --expect on APK: four libQnn + sherpa in arm64-v8a, licences."""
    lib_bytes = lib_bytes or {name: name.encode() for name in LIBQNN}
    lib_bytes = dict(lib_bytes)
    lib_bytes.setdefault(SHERPA, SHERPA.encode())
    entries = {"AndroidManifest.xml": b"<manifest/>", "classes.dex": b"dex\n"}
    for name, data in lib_bytes.items():
        entries[f"lib/{ARM64}/{name}"] = data
    for asset in LICENCES:
        entries[asset] = b"notice\n"
    return entries


def make_apk(directory, name, entries):
    path = Path(directory) / name
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for entry, data in entries.items():
            zf.writestr(entry, data)
    return path


def write_pins(directory, names):
    lines = []
    for name in names:
        lines.append(f"{name} {sha(name.encode())}")
    path = Path(directory) / "pins.txt"
    path.write_text("\n".join(lines) + "\n")
    return path


class NpuCaptionsApkCheck(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.tmp = Path(self._tmp.name)
        self.pins = write_pins(self.tmp, list(LIBQNN) + [SHERPA])

    def run_check(self, apk, *args):
        return subprocess.run(
            [sys.executable, "-B", str(SCRIPT), *args, str(apk)],
            capture_output=True, text=True, timeout=60,
        )

    def run_on(self, apk):
        return self.run_check(apk, "--expect", "on", "--pins", str(self.pins))

    def run_off(self, apk):
        return self.run_check(apk, "--expect", "off", "--pins", str(self.pins))

    def assert_pass_on(self, apk):
        r = self.run_on(apk)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("PASS", r.stdout)
        self.assertNotIn("VIOLATION", r.stdout)

    def assert_violation(self, apk, needle, on=True):
        r = self.run_on(apk) if on else self.run_off(apk)
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("VIOLATION", r.stdout)
        self.assertIn(needle, r.stdout)

    # -- clean APKs pass -------------------------------------------------------

    def test_clean_on_apk_passes(self):
        apk = make_apk(self.tmp, "on.apk", on_entries())
        self.assert_pass_on(apk)

    def test_clean_off_apk_passes(self):
        apk = make_apk(self.tmp, "off.apk", {"AndroidManifest.xml": b"<m/>", "classes.dex": b"d"})
        r = self.run_off(apk)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("PASS", r.stdout)

    # -- on: pinned hashes -----------------------------------------------------

    def test_wrong_libqnn_hash_fails(self):
        entries = on_entries()
        entries["lib/arm64-v8a/libQnnHtp.so"] = b"tampered"
        apk = make_apk(self.tmp, "hash.apk", entries)
        self.assert_violation(apk, "libQnnHtp.so sha256")

    def test_wrong_sherpa_hash_fails_when_pinned(self):
        entries = on_entries()
        entries["lib/arm64-v8a/libsherpa-onnx-jni.so"] = b"tampered"
        apk = make_apk(self.tmp, "sherpahash.apk", entries)
        self.assert_violation(apk, "libsherpa-onnx-jni.so sha256")

    def test_default_pins_cover_the_speech_library(self):
        apk = make_apk(self.tmp, "defaultpins.apk", on_entries())
        result = self.run_check(apk, "--expect", "on")
        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn("libsherpa-onnx-jni.so sha256", result.stdout + result.stderr)

    def test_library_nobody_pinned_fails_on_and_off(self):
        for name in ("libQnnHtpV68Stub.so", "libsherpa-other.so"):
            entries = on_entries()
            entries[f"lib/arm64-v8a/{name}"] = b"extra"
            self.assert_violation(make_apk(self.tmp, "extra-on.apk", entries), name)
            plain = {"AndroidManifest.xml": b"<manifest/>", f"lib/arm64-v8a/{name}": b"extra"}
            self.assert_violation(make_apk(self.tmp, "extra-off.apk", plain), name, on=False)

    # -- on: placement ---------------------------------------------------------

    def test_missing_libqnn_fails(self):
        entries = on_entries()
        del entries["lib/arm64-v8a/libQnnSystem.so"]
        apk = make_apk(self.tmp, "missing.apk", entries)
        self.assert_violation(apk, "missing lib/arm64-v8a/libQnnSystem.so")

    def test_missing_sherpa_fails(self):
        entries = on_entries()
        del entries["lib/arm64-v8a/libsherpa-onnx-jni.so"]
        apk = make_apk(self.tmp, "nosherpa.apk", entries)
        self.assert_violation(apk, "missing lib/arm64-v8a/libsherpa-onnx-jni.so")

    def test_libqnn_in_32bit_fails(self):
        entries = on_entries()
        del entries["lib/arm64-v8a/libQnnHtp.so"]
        entries["lib/armeabi-v7a/libQnnHtp.so"] = b"libQnnHtp.so"
        apk = make_apk(self.tmp, "32bit.apk", entries)
        self.assert_violation(apk, "outside arm64-v8a: lib/armeabi-v7a/libQnnHtp.so")

    def test_sherpa_in_32bit_fails(self):
        entries = on_entries()
        del entries["lib/arm64-v8a/libsherpa-onnx-jni.so"]
        entries["lib/armeabi-v7a/libsherpa-onnx-jni.so"] = b"x"
        apk = make_apk(self.tmp, "32bitsherpa.apk", entries)
        self.assert_violation(apk, "outside arm64-v8a: lib/armeabi-v7a/libsherpa-onnx-jni.so")

    def test_libqnn_in_x86_fails(self):
        entries = on_entries()
        entries["lib/x86/libQnnHtp.so"] = b"libQnnHtp.so"
        apk = make_apk(self.tmp, "x86.apk", entries)
        self.assert_violation(apk, "outside arm64-v8a: lib/x86/libQnnHtp.so")

    def test_payload_outside_lib_shape_fails(self):
        entries = on_entries()
        entries["assets/libQnnHtp.so"] = b"libQnnHtp.so"
        apk = make_apk(self.tmp, "shape.apk", entries)
        self.assert_violation(apk, "NPU payload outside lib/<abi>/ assets/libQnnHtp.so")

    def test_payload_nested_dir_fails(self):
        entries = on_entries()
        entries["lib/arm64-v8a/sub/libQnnHtp.so"] = b"libQnnHtp.so"
        apk = make_apk(self.tmp, "nested.apk", entries)
        self.assert_violation(apk, "NPU payload outside lib/<abi>/")

    # -- on: forbidden families -------------------------------------------------

    def test_libmoonshine_fails(self):
        entries = on_entries()
        entries["lib/arm64-v8a/libmoonshine.so"] = b"elf"
        apk = make_apk(self.tmp, "moonshine.apk", entries)
        self.assert_violation(apk, "packaged forbidden payload lib/arm64-v8a/libmoonshine.so")

    def test_libonnxruntime_fails(self):
        entries = on_entries()
        entries["lib/arm64-v8a/libonnxruntime.so"] = b"elf"
        apk = make_apk(self.tmp, "onnx.apk", entries)
        self.assert_violation(apk, "packaged forbidden payload lib/arm64-v8a/libonnxruntime.so")

    # -- on: licence and notice assets ------------------------------------------

    def test_missing_notice_asset_fails(self):
        entries = on_entries()
        del entries["assets/licenses/qnn-runtime-NOTICE.txt"]
        apk = make_apk(self.tmp, "notice.apk", entries)
        self.assert_violation(apk, "missing licence/notice asset assets/licenses/qnn-runtime-NOTICE.txt")

    def test_missing_licence_asset_fails(self):
        entries = on_entries()
        del entries["assets/licenses/OPENMDW-1.1.txt"]
        apk = make_apk(self.tmp, "licence.apk", entries)
        self.assert_violation(apk, "missing licence/notice asset assets/licenses/OPENMDW-1.1.txt")

    # -- off: none of them ------------------------------------------------------

    def test_off_with_libqnn_fails(self):
        apk = make_apk(self.tmp, "offqnn.apk", {
            "lib/arm64-v8a/libQnnHtp.so": b"elf",
        })
        self.assert_violation(apk, "NPU payload packaged without the switch", on=False)

    def test_off_with_sherpa_fails(self):
        apk = make_apk(self.tmp, "offsherpa.apk", {
            "lib/armeabi-v7a/libsherpa-onnx-jni.so": b"elf",
        })
        self.assert_violation(apk, "NPU payload packaged without the switch", on=False)

    def test_off_clean_licence_assets_ignored(self):
        # off only grades the NPU payload: licence assets may be present or not
        apk = make_apk(self.tmp, "offassets.apk", {
            "assets/licenses/qnn-runtime-NOTICE.txt": b"n",
        })
        r = self.run_off(apk)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    # -- bad input exits nonzero ------------------------------------------------

    def test_missing_file_exits_nonzero(self):
        missing = self.tmp / "nope.apk"
        r = self.run_on(missing)
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(r.returncode, 2)
        self.assertIn("ERROR", r.stderr)

    def test_bad_zip_exits_nonzero(self):
        bad = self.tmp / "bad.apk"
        bad.write_bytes(b"this is not a zip file at all")
        r = self.run_on(bad)
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(r.returncode, 2)
        self.assertIn("ERROR", r.stderr)

    def test_usage_exits_two(self):
        r = subprocess.run([sys.executable, "-B", str(SCRIPT)], capture_output=True, text=True)
        self.assertEqual(r.returncode, 2)

    def test_bad_expect_value_exits_two(self):
        apk = make_apk(self.tmp, "any.apk", {})
        r = self.run_check(apk, "--expect", "maybe")
        self.assertEqual(r.returncode, 2)

    def test_multiple_apks_aggregate(self):
        clean = make_apk(self.tmp, "clean.apk", on_entries())
        bad = make_apk(self.tmp, "bad.apk", {"lib/arm64-v8a/libQnnHtp.so": b"elf"})
        r = subprocess.run(
            [sys.executable, "-B", str(SCRIPT), "--expect", "off", str(clean), str(bad)],
            capture_output=True, text=True, timeout=60,
        )
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("VIOLATION", r.stdout)
        self.assertIn(str(bad), r.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
