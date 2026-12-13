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
