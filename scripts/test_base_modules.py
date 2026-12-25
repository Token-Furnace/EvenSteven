import base64
import tempfile
import unittest
import warnings
from pathlib import Path
from zipfile import ZipFile

from check_base_modules import check

# Minimal but real-shaped ELF shared objects (ET_DYN, .dynsym with a null and
# one defined export) so fixtures pass the stand-in stub inspection below
# STUB_MAX_BYTES; they keep testing whitelist/duplicate/base rules, not ELF
# payload realism. arm64-v8a -> ELF64 AArch64, armeabi-v7a -> ELF32 ARM.
ELF64_AARCH64 = base64.b64decode(
    "f0VMRgIBAQAAAAAAAAAAAAMAtwABAAAAAAAAAAAAAABAAAAAAAAAAAADAAAAAAAAAAAAAEAAOAACAEAABAADAAEAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAQAAAAAAAAAQAAAAAAAAAgAAAAYAAAAAAQAAAAAAAAABAAAAAAAAAAEAAAAAAABgAAAAAAAAAGAAAAAAAAAACAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA4AAAAAAAAAAQAAAAAAAAAFAAAAAAAAAGABAAAAAAAABgAAAAAAAABtAQAAAAAAAAoAAAAAAAAADQAAAAAAAAALAAAAAAAAABgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABmYWtlX2V4cG9ydAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAAAEgABAAAQAAAAAAAACAAAAAAAAAAALmR5bnN5bQAuZHluc3RyAC5zaHN0cnRhYgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAALAAAAAgAAAAAAAABtAQAAAAAAAG0BAAAAAAAAMAAAAAAAAAAAAAAAAAAAAAgAAAAAAAAAGAAAAAAAAAAJAAAAAwAAAAIAAAAAAAAAYAEAAAAAAABgAQAAAAAAAA0AAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAAAAEQAAAAMAAAAAAAAAAAAAAJ0BAAAAAAAAnQEAAAAAAAAbAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAA=="
)
ELF32_ARM = base64.b64decode(
    "f0VMRgEBAQAAAAAAAAAAAAMAKAABAAAAAAAAADQAAACAAgAAAAAAADQAIAACACgABAADAAEAAAAEAAAAAAAAAAAAAAAAAAAAAAEAAAABAAAAEAAAAgAAAAYAAAAAAQAAAAEAAAABAABQAAAAUAAAAAgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA4AAAABAAAABQAAAFABAAAGAAAAXQEAAAoAAAANAAAACwAAABAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAGZha2VfZXhwb3J0AAAAAAAAAAAAAAAAAAAAAAABAAAAEgABAAAQAAAIAAAAAC5keW5zeW0ALmR5bnN0cgAuc2hzdHJ0YWIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAAACwAAAAIAAABdAQAAXQEAACAAAAAAAAAAAAAAAAgAAAAQAAAACQAAAAMAAAACAAAAUAEAAFABAAANAAAAAAAAAAAAAAABAAAAAAAAABEAAAADAAAAAAAAAH0BAAB9AQAAGwAAAAAAAAAAAAAAAQAAAAAAAAA="
)


def elf_bytes(path):
    return ELF32_ARM if "armeabi-v7a" in path else ELF64_AARCH64


class BaseModuleTests(unittest.TestCase):
    def check_entries(self, *paths, suffix=".aab"):
        with tempfile.TemporaryDirectory() as directory:
            artifact = Path(directory) / ("app" + suffix)
            with ZipFile(artifact, "w") as archive:
                for path in paths:
                    archive.writestr(path, elf_bytes(path))
            return check(artifact)

    def test_optional_module_allowed_outside_base(self):
        self.assertEqual(1, self.check_entries("base/lib/arm64-v8a/libc++_shared.so",
                                              "voice/lib/arm64-v8a/libbaresip.so"))

    def test_new_base_dependency_rejected(self):
        for name in ("base/lib/arm64-v8a/libbaresip.so", "base/assets/libnew.so",
                     "base/lib/unknown/libgojni.so"):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, "Unexpected"):
                self.check_entries("base/lib/arm64-v8a/libgojni.so", name)

    def test_gojni_always_allowed_in_base(self):
        # The Tailscale bridge library is always built, so libgojni.so stays
        # allowlisted in every build (no AAR-less forbid branch anymore).
        with tempfile.TemporaryDirectory() as directory:
            artifact = Path(directory) / "app.aab"
            with ZipFile(artifact, "w") as archive:
                archive.writestr("base/lib/arm64-v8a/libgojni.so",
                                 elf_bytes("base/lib/arm64-v8a/libgojni.so"))
                archive.writestr("base/lib/arm64-v8a/libc++_shared.so",
                                 elf_bytes("base/lib/arm64-v8a/libc++_shared.so"))
            self.assertEqual(2, check(artifact))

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

    def test_sqlcipher_allowed_in_base(self):
        # #851: the encrypted event log is base storage, so its native core is
        # allowlisted for the shipped base ABIs (reviewed in the :eventlog PR).
        self.assertEqual(
            2,
            self.check_entries("base/lib/arm64-v8a/libsqlcipher.so",
                               "base/lib/armeabi-v7a/libsqlcipher.so"),
        )

    def test_caption_libraries_only_where_they_belong(self):
        # #834: the call audio tap on every phone, the NPU engine on arm64 only.
        self.assertEqual(
            4,
            self.check_entries("base/lib/arm64-v8a/libevensteven_tap.so",
                               "base/lib/armeabi-v7a/libevensteven_tap.so",
                               "base/lib/arm64-v8a/libsherpa-onnx-jni.so",
                               "base/lib/arm64-v8a/libQnnHtp.so"),
        )
        for name in ("base/lib/armeabi-v7a/libsherpa-onnx-jni.so",
                     "base/lib/armeabi-v7a/libQnnHtp.so",
                     "base/lib/arm64-v8a/libQnnCpu.so",
                     "base/lib/arm64-v8a/libonnxruntime.so"):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, "Unexpected"):
                self.check_entries("base/lib/arm64-v8a/libevensteven_tap.so", name)

    def check_required_cellular(self, *paths):
        with tempfile.TemporaryDirectory() as directory:
            artifact = Path(directory) / "app.aab"
            with ZipFile(artifact, "w") as archive:
                for path in paths:
                    archive.writestr(path, elf_bytes(path))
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


# #1091 stand-in stub: the empty CMake libmediastreamer2.so (1616 bytes, ELF64
# AArch64 ET_DYN, soname libmediastreamer2.so, .dynsym holding only the null
# symbol) that replaced the real 7.8 MiB Linphone AAR library in a release APK.
STANDIN1616 = base64.b64decode(
    "f0VMRgIBAQAAAAAAAAAAAAMAtwABAAAAAAAAAAAAAABAAAAAAAAAABAFAAAAAAAAAAAAAEAAOAADAEAABQADAAEAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAABAAAAAAAAAAQAAAAAAAAAQAAAAYAAAAABAAAAAAAAAAEAAAAAAAAAAQAAAAAAACAAAAAAAAAAIAAAAAAAAAAABAAAAAAAAACAAAABgAAAAAEAAAAAAAAAAQAAAAAAAAABAAAAAAAAIAAAAAAAAAAgAAAAAAAAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA4AAAAAAAAAAQAAAAAAAAAFAAAAAAAAAIAEAAAAAAAABgAAAAAAAACWBAAAAAAAAAoAAAAAAAAAFgAAAAAAAAALAAAAAAAAABgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAGxpYm1lZGlhc3RyZWFtZXIyLnNvAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAuZHluc3ltAC5keW5zdHIALnNoc3RydGFiAC5keW5hbWljAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAALAAAAAgAAAAAAAACWBAAAAAAAAJYEAAAAAAAAGAAAAAAAAAAAAAAAAAAAAAgAAAAAAAAAGAAAAAAAAAAJAAAAAwAAAAIAAAAAAAAAgAQAAAAAAACABAAAAAAAABYAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAAAAEQAAAAMAAAAAAAAAAAAAAK4EAAAAAAAArgQAAAAAAAAkAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAABsAAAAGAAAABgAAAAAAAAAABAAAAAAAAAAEAAAAAAAAgAAAAAAAAAAAAAAAAAAAAAgAAAAAAAAAEAAAAAAAAAA="
)
REAL_SIZE = 7873520


class StandinStubTests(unittest.TestCase):
    def write_apk(self, entries):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        artifact = Path(directory.name) / "app.apk"
        with ZipFile(artifact, "w") as archive:
            for path, content in entries:
                archive.writestr(path, content)
        return artifact

    def run_cli(self, artifact):
        import subprocess
        import sys
        return subprocess.run(
            [sys.executable, str(Path(__file__).with_name("check_base_modules.py")),
             str(artifact)],
            capture_output=True, text=True, timeout=60,
        )

    def test_standin_stub_libmediastreamer2_fails_the_build(self):
        artifact = self.write_apk([
            ("lib/arm64-v8a/libc++_shared.so", ELF64_AARCH64),
            ("lib/arm64-v8a/libmediastreamer2.so", STANDIN1616),
        ])
        result = self.run_cli(artifact)
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("lib/arm64-v8a/libmediastreamer2.so", result.stdout + result.stderr)

    def test_real_size_libmediastreamer2_passes(self):
        artifact = self.write_apk([
            ("lib/arm64-v8a/libc++_shared.so", ELF64_AARCH64),
            ("lib/arm64-v8a/libmediastreamer2.so", b"\x00" * REAL_SIZE),
        ])
        result = self.run_cli(artifact)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_standin_stub_other_library_fails(self):
        artifact = self.write_apk([
            ("lib/armeabi-v7a/libc++_shared.so", ELF32_ARM),
            ("lib/armeabi-v7a/liblinphone.so", STANDIN1616),
        ])
        result = self.run_cli(artifact)
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("lib/armeabi-v7a/liblinphone.so", result.stdout + result.stderr)

    def test_wrong_architecture_stub_fails(self):
        artifact = self.write_apk([
            ("lib/armeabi-v7a/libc++_shared.so", ELF32_ARM),
            ("lib/armeabi-v7a/libmediastreamer2.so", STANDIN1616),
        ])
        result = self.run_cli(artifact)
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)

    def test_mediastreamer2_without_ms_exports_fails(self):
        artifact = self.write_apk([
            ("lib/arm64-v8a/libc++_shared.so", ELF64_AARCH64),
            ("lib/arm64-v8a/libmediastreamer2.so", ELF64_AARCH64),
        ])
        result = self.run_cli(artifact)
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("ms_", result.stdout + result.stderr)

    def test_non_elf_tiny_library_fails(self):
        artifact = self.write_apk([
            ("lib/arm64-v8a/libc++_shared.so", b"placeholder"),
        ])
        result = self.run_cli(artifact)
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)

    def test_standin_stub_x86_64_entry_fails(self):
        import struct
        standin = bytearray(STANDIN1616)
        struct.pack_into("<H", standin, 18, 62)  # retag the stand-in as x86-64
        base = bytearray(ELF64_AARCH64)
        struct.pack_into("<H", base, 18, 62)
        artifact = self.write_apk([
            ("lib/x86_64/libc++_shared.so", bytes(base)),
            ("lib/x86_64/libmediastreamer2.so", bytes(standin)),
        ])
        result = self.run_cli(artifact)
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("lib/x86_64/libmediastreamer2.so", result.stdout + result.stderr)
