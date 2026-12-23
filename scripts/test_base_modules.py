import tempfile
import unittest
import warnings
from pathlib import Path
from zipfile import ZipFile

from check_base_modules import check


class BaseModuleTests(unittest.TestCase):
    def check_entries(self, *paths, suffix=".aab"):
        with tempfile.TemporaryDirectory() as directory:
            artifact = Path(directory) / ("app" + suffix)
            with ZipFile(artifact, "w") as archive:
                for path in paths:
                    archive.writestr(path, b"placeholder")
            return check(artifact)

    def test_optional_module_allowed_outside_base(self):
        self.assertEqual(1, self.check_entries("base/lib/arm64-v8a/libc++_shared.so",
                                              "voice/lib/arm64-v8a/libbaresip.so"))

    def test_new_base_dependency_rejected(self):
        for name in ("base/lib/arm64-v8a/libbaresip.so", "base/assets/libnew.so",
                     "base/lib/unknown/libgojni.so"):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, "Unexpected"):
                self.check_entries("base/lib/arm64-v8a/libgojni.so", name)

    def test_empty_base_rejected(self):
        with self.assertRaisesRegex(ValueError, "No base"):
            self.check_entries("feature/lib/arm64-v8a/libgojni.so")

    def test_duplicate_rejected(self):
        name = "base/lib/arm64-v8a/libgojni.so"
        with warnings.catch_warnings(), self.assertRaisesRegex(ValueError, "Duplicate"):
            warnings.simplefilter("ignore", UserWarning)
            self.check_entries(name, name)

    def test_apk(self):
        self.assertEqual(1, self.check_entries("lib/armeabi-v7a/liblinphone.so", suffix=".apk"))

    def test_stub_libmediastreamer2_rejected(self):
        # #1091: the empty CMake link stand-in must never ship as the real library.
        name = "base/lib/arm64-v8a/libmediastreamer2.so"
        with self.assertRaisesRegex(ValueError, "stand-in"):
            self.check_entries(name)

    def test_real_size_libmediastreamer2_allowed(self):
        import check_base_modules
        with tempfile.TemporaryDirectory() as directory:
            artifact = Path(directory) / "app.aab"
            with ZipFile(artifact, "w") as archive:
                archive.writestr("base/lib/arm64-v8a/libc++_shared.so", b"placeholder")
                archive.writestr(
                    "base/lib/arm64-v8a/libmediastreamer2.so",
                    b"x" * check_base_modules.REAL_MS2_MIN_BYTES)
            self.assertEqual(2, check(artifact))

    def test_sqlcipher_allowed_in_base(self):
        # #851: the encrypted event log is base storage, so its native core is
        # allowlisted for the shipped base ABIs (reviewed in the :eventlog PR).
        self.assertEqual(
            2,
            self.check_entries("base/lib/arm64-v8a/libsqlcipher.so",
                               "base/lib/armeabi-v7a/libsqlcipher.so"),
        )

    def check_required_cellular(self, *paths):
        with tempfile.TemporaryDirectory() as directory:
            artifact = Path(directory) / "app.aab"
            with ZipFile(artifact, "w") as archive:
                for path in paths:
                    archive.writestr(path, b"placeholder")
            return check(artifact, require_cellular_base=True)

    def test_sqlcipher_is_not_optional_network_code(self):
        # --require-cellular-base exists to keep optional SIP/embedded
        # networking out of the cellular base; SQLCipher is storage, so the
        # allowlist entry must not turn it into a rejected offender...
        self.assertEqual(1, self.check_required_cellular("base/lib/arm64-v8a/libsqlcipher.so"))

    def test_require_cellular_base_still_rejects_sip(self):
        # ...while the mode keeps rejecting SIP libraries.
        with self.assertRaisesRegex(ValueError, "Cellular base"):
            self.check_required_cellular("base/lib/arm64-v8a/liblinphone.so")
