import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

from check_base_modules import check

import test_base_modules

SCRIPT = Path(__file__).with_name("check_base_modules.py")
BASE_ARM64 = "base/lib/arm64-v8a/libc++_shared.so"
BASE_V7A = "base/lib/armeabi-v7a/libc++_shared.so"


class CellularBaseTests(unittest.TestCase):
    def make_artifact(self, *paths, suffix=".aab"):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        artifact = Path(directory.name) / ("app" + suffix)
        with ZipFile(artifact, "w") as archive:
            for path in paths:
                archive.writestr(path, test_base_modules.elf_bytes(path))
        return artifact

    def run_cli(self, *args):
        return subprocess.run(
            [sys.executable, str(SCRIPT), *args],
            capture_output=True, text=True, timeout=30,
        )


    def test_aab_sip_in_base_rejected_and_reported(self):
        offender = "base/lib/arm64-v8a/liblinphone.so"
        artifact = self.make_artifact(BASE_ARM64, offender)
        with self.assertRaises(ValueError) as ctx:
            check(artifact, require_cellular_base=True)
        self.assertIn(offender, str(ctx.exception))

    def test_aab_embedded_in_base_rejected_and_reported(self):
        offender = "base/lib/arm64-v8a/libgojni.so"
        artifact = self.make_artifact(BASE_ARM64, offender)
        with self.assertRaises(ValueError) as ctx:
            check(artifact, require_cellular_base=True)
        self.assertIn(offender, str(ctx.exception))

    def test_aab_optional_outside_base_allowed(self):
        artifact = self.make_artifact(
            BASE_ARM64,
            "voice/lib/arm64-v8a/liblinphone.so",
            "split_config.arm64_v8a/lib/arm64-v8a/libgojni.so",
            "feature/lib/armeabi-v7a/libmswebrtc.so",
        )
        self.assertEqual(1, check(artifact, require_cellular_base=True))

    def test_apk_sip_rejected(self):
        offender = "lib/arm64-v8a/liblinphone.so"
        artifact = self.make_artifact("lib/arm64-v8a/libc++_shared.so", offender, suffix=".apk")
        with self.assertRaises(ValueError) as ctx:
            check(artifact, require_cellular_base=True)
        self.assertIn(offender, str(ctx.exception))

    def test_apk_embedded_rejected(self):
        offender = "lib/armeabi-v7a/libgojni.so"
        artifact = self.make_artifact("lib/armeabi-v7a/libc++_shared.so", offender, suffix=".apk")
        with self.assertRaises(ValueError) as ctx:
            check(artifact, require_cellular_base=True)
        self.assertIn(offender, str(ctx.exception))

    def test_apk_clean_cellular_passes(self):
        artifact = self.make_artifact(
            "lib/arm64-v8a/libc++_shared.so",
            "lib/arm64-v8a/libandroidx.graphics.path.so",
            "lib/armeabi-v7a/libc++_shared.so",
            suffix=".apk",
        )
        self.assertEqual(3, check(artifact, require_cellular_base=True))

    def test_one_abi_with_optional_code_is_rejected(self):
        offender = "base/lib/armeabi-v7a/liblinphone.so"
        artifact = self.make_artifact(BASE_ARM64, BASE_V7A, offender)
        with self.assertRaises(ValueError) as ctx:
            check(artifact, require_cellular_base=True)
        self.assertIn(offender, str(ctx.exception))

    def test_all_offenders_reported(self):
        offenders = [
            "base/lib/arm64-v8a/liblinphone.so",
            "base/lib/arm64-v8a/libgojni.so",
            "base/lib/armeabi-v7a/libZXing.so",
        ]
        artifact = self.make_artifact(BASE_ARM64, *offenders)
        with self.assertRaises(ValueError) as ctx:
            check(artifact, require_cellular_base=True)
        for offender in offenders:
            self.assertIn(offender, str(ctx.exception))

    def test_default_still_allows_optional_in_base(self):
        aab = self.make_artifact(BASE_ARM64, "base/lib/arm64-v8a/liblinphone.so",
                                 "base/lib/arm64-v8a/libgojni.so")
        self.assertEqual(3, check(aab))
        apk = self.make_artifact("lib/arm64-v8a/liblinphone.so", suffix=".apk")
        self.assertEqual(1, check(apk))

    def test_cellular_still_enforces_ceiling_and_empty(self):
        unknown = self.make_artifact(BASE_ARM64, "base/lib/arm64-v8a/libbaresip.so")
        with self.assertRaisesRegex(ValueError, "Unexpected"):
            check(unknown, require_cellular_base=True)
        empty = self.make_artifact("voice/lib/arm64-v8a/liblinphone.so")
        with self.assertRaisesRegex(ValueError, "No base"):
            check(empty, require_cellular_base=True)


    def test_cli_requires_an_artifact(self):
        result = self.run_cli("--require-cellular-base")
        self.assertNotEqual(0, result.returncode)

    def test_cli_clean_aab_passes(self):
        artifact = self.make_artifact(BASE_ARM64, "voice/lib/arm64-v8a/liblinphone.so")
        result = self.run_cli("--require-cellular-base", str(artifact))
        self.assertEqual(0, result.returncode, result.stderr)

    def test_cli_offender_aab_fails_and_reports(self):
        offender = "base/lib/arm64-v8a/liblinphone.so"
        artifact = self.make_artifact(BASE_ARM64, offender)
        result = self.run_cli("--require-cellular-base", str(artifact))
        self.assertNotEqual(0, result.returncode)
        self.assertIn(offender, result.stdout + result.stderr)

    def test_cli_offender_apk_fails_and_reports(self):
        offender = "lib/arm64-v8a/libgojni.so"
        artifact = self.make_artifact("lib/arm64-v8a/libc++_shared.so", offender, suffix=".apk")
        result = self.run_cli("--require-cellular-base", str(artifact))
        self.assertNotEqual(0, result.returncode)
        self.assertIn(offender, result.stdout + result.stderr)

    def test_cli_default_offender_passes_without_flag(self):
        artifact = self.make_artifact(BASE_ARM64, "base/lib/arm64-v8a/liblinphone.so")
        result = self.run_cli(str(artifact))
        self.assertEqual(0, result.returncode, result.stderr)

    def test_cli_mixed_artifacts_any_offender_fails(self):
        clean = self.make_artifact(BASE_ARM64)
        offender = "base/lib/arm64-v8a/liblinphone.so"
        dirty = self.make_artifact(BASE_ARM64, offender)
        result = self.run_cli("--require-cellular-base", str(clean), str(dirty))
        self.assertNotEqual(0, result.returncode)
        self.assertIn(offender, result.stdout + result.stderr)

    def test_cli_flag_between_artifacts(self):
        apk = self.make_artifact("lib/arm64-v8a/libc++_shared.so", suffix=".apk")
        bundle = self.make_artifact(BASE_ARM64)
        result = self.run_cli(str(apk), "--require-cellular-base", str(bundle))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(2, result.stdout.count("base libraries"))

    def test_cli_flag_after_artifact(self):
        offender = "base/lib/arm64-v8a/libgojni.so"
        artifact = self.make_artifact(BASE_ARM64, offender)
        result = self.run_cli(str(artifact), "--require-cellular-base")
        self.assertNotEqual(0, result.returncode)
        self.assertIn(offender, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
