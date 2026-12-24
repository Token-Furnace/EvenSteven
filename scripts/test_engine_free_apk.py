#!/usr/bin/env python3
"""Hermetic tests for scripts/check_engine_free_apk.py (issue #25 owed (b)).

Synthetic APKs only (zipfile): the checker reads zip entries, so fake bytes
are the input it consumes. Every forbidden family gets its own negative, the
documented non-families (gojni by default, msamr) their positive, and bad
input its nonzero exit.

Run from repo root:  python3 -m unittest discover -s scripts -p 'test_*.py'
(or)                  python3 scripts/test_engine_free_apk.py
"""

import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "check_engine_free_apk.py"

CLEAN_ENTRIES = {
    "AndroidManifest.xml": b"<manifest/>",
    "classes.dex": b"dex\n",
    "lib/arm64-v8a/libmsamr.so": b"elf",
    "lib/arm64-v8a/libgojni.so": b"elf",
    "lib/arm64-v8a/libsqlcipher.so": b"elf",
    "lib/armeabi-v7a/libmsamr.so": b"elf",
}


def make_apk(directory, name, extra):
    """extra: {entry_name: bytes} merged over CLEAN_ENTRIES; returns path."""
    entries = dict(CLEAN_ENTRIES)
    entries.update(extra)
    path = Path(directory) / name
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for entry, data in entries.items():
            zf.writestr(entry, data)
    return path


class EngineFreeApkCheck(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.tmp = Path(self._tmp.name)

    def run_check(self, apk, *args):
        return subprocess.run(
            [sys.executable, "-B", str(SCRIPT), *args, str(apk)],
            capture_output=True, text=True, timeout=60,
        )

    def assert_pass(self, apk, *args):
        r = self.run_check(apk, *args)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("PASS", r.stdout)
        self.assertNotIn("VIOLATION", r.stdout)

    def assert_violation(self, apk, needle, *args):
        r = self.run_check(apk, *args)
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("VIOLATION", r.stdout)
        self.assertIn(needle, r.stdout)

    # -- clean and documented non-families pass -------------------------------

    def test_clean_apk_passes(self):
        apk = make_apk(self.tmp, "clean.apk", {})
        self.assert_pass(apk)

    def test_msamr_present_passes(self):
        # documented: engineFree does not drop the AMR codec (codec-less base
        # is a separate owner decision); msamr must never fail by default.
        apk = make_apk(self.tmp, "msamr.apk", {})
        self.assert_pass(apk)

    def test_gojni_present_passes_default(self):
        # @main engineFree APKs legitimately contain the bundled bridge gojni.
        apk = make_apk(self.tmp, "gojni.apk", {})
        self.assert_pass(apk)

    def test_gojni_present_fails_with_forbid_gojni(self):
        apk = make_apk(self.tmp, "gojni.apk", {})
        r = self.run_check(apk, "--forbid-gojni")
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("gojni", r.stdout)

    def test_evensteven_provider_service_passes(self):
        # documented exclusion: the EvenSteven module provider FQCN is not in
        # the services floor; a baresip registration must stay green.
        apk = make_apk(self.tmp, "provider.apk", {
            "META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider":
                b"org.evensteven.phone.sip.baresip.BaresipSipEngineFactoryProvider\n",
        })
        self.assert_pass(apk)

    # -- forbidden lib payloads fail ------------------------------------------

    def test_liblinphone_fails(self):
        apk = make_apk(self.tmp, "linphone.apk", {
            "lib/arm64-v8a/liblinphone.so": b"elf",
        })
        self.assert_violation(apk, "liblinphone")

    def test_liblinphone_jni_fails(self):
        apk = make_apk(self.tmp, "linphonejni.apk", {
            "lib/arm64-v8a/liblinphone-jni.so": b"elf",
        })
        self.assert_violation(apk, "liblinphone-jni.so")

    def test_liblinphone_case_variant_fails(self):
        # case-insensitive on the lib name: a repackaged case variant fails.
        apk = make_apk(self.tmp, "case.apk", {
            "lib/arm64-v8a/LibLinPhone.so": b"elf",
        })
        self.assert_violation(apk, "LibLinPhone.so")

    def test_libbaresip_fails(self):
        apk = make_apk(self.tmp, "baresip.apk", {
            "lib/arm64-v8a/libbaresip.so": b"elf",
        })
        self.assert_violation(apk, "libbaresip")

    def test_libmoonshine_fails(self):
        apk = make_apk(self.tmp, "moonshine.apk", {
            "lib/arm64-v8a/libmoonshine.so": b"elf",
        })
        self.assert_violation(apk, "libmoonshine")

    def test_libmoonshine_jni_fails(self):
        apk = make_apk(self.tmp, "moonshinejni.apk", {
            "lib/arm64-v8a/libmoonshine-jni.so": b"elf",
        })
        self.assert_violation(apk, "libmoonshine-jni.so")

    def test_libonnxruntime_fails(self):
        apk = make_apk(self.tmp, "onnx.apk", {
            "lib/arm64-v8a/libonnxruntime.so": b"elf",
        })
        self.assert_violation(apk, "libonnxruntime")

    def test_each_forbidden_lib_fails_in_other_abi(self):
        apk = make_apk(self.tmp, "abi.apk", {
            "lib/armeabi-v7a/liblinphone.so": b"elf",
        })
        self.assert_violation(apk, "lib/armeabi-v7a/liblinphone.so")

    # -- services linphone registrations fail ---------------------------------

    def test_services_path_linphone_fails(self):
        apk = make_apk(self.tmp, "svcpath.apk", {
            "META-INF/services/org.linphone.core.Core": b"",
        })
        self.assert_violation(apk, "linphone service registration")

    def test_services_path_linphone_case_fails(self):
        apk = make_apk(self.tmp, "svccase.apk", {
            "META-INF/services/org.evensteven.phone.sip.LinphoneThing": b"",
        })
        self.assert_violation(apk, "linphone service registration")

    def test_services_content_org_linphone_fails(self):
        apk = make_apk(self.tmp, "svccontent.apk", {
            "META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider":
                b"org.evensteven.phone.sip.LinphoneSipEngineFactoryProvider\n"
                b"org.linphone.core.Core\n",
        })
        self.assert_violation(apk, "org.linphone content")

    def test_services_content_only_evensteven_provider_passes(self):
        # the EvenSteven provider FQCN alone (no org.linphone reference) is
        # outside the documented floor.
        apk = make_apk(self.tmp, "svconly.apk", {
            "META-INF/services/org.evensteven.phone.sip.SipEngineFactoryProvider":
                b"org.evensteven.phone.sip.LinphoneSipEngineFactoryProvider\n",
        })
        self.assert_pass(apk)

    # -- bad input exits nonzero ----------------------------------------------

    def test_missing_file_exits_nonzero(self):
        missing = self.tmp / "nope.apk"
        r = self.run_check(missing)
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(r.returncode, 2)
        self.assertIn("ERROR", r.stderr)

    def test_bad_zip_exits_nonzero(self):
        bad = self.tmp / "bad.apk"
        bad.write_bytes(b"this is not a zip file at all")
        r = self.run_check(bad)
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(r.returncode, 2)
        self.assertIn("ERROR", r.stderr)

    def test_directory_as_apk_exits_nonzero(self):
        r = self.run_check(self.tmp)
        self.assertNotEqual(r.returncode, 0)

    def test_usage_exits_two(self):
        r = subprocess.run(
            [sys.executable, "-B", str(SCRIPT)], capture_output=True, text=True,
        )
        self.assertEqual(r.returncode, 2)

    def test_multiple_apks_aggregate(self):
        clean = make_apk(self.tmp, "clean.apk", {})
        bad = make_apk(self.tmp, "bad.apk", {
            "lib/arm64-v8a/liblinphone.so": b"elf",
        })
        r = subprocess.run(
            [sys.executable, "-B", str(SCRIPT), str(clean), str(bad)],
            capture_output=True, text=True, timeout=60,
        )
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("VIOLATION", r.stdout)
        self.assertIn(str(bad), r.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
