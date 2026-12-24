"""Packaged-class guard tests (synthetic, stdlib only)."""

import io
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import check_packaged_classes as guard  # noqa: E402


def make_zip(entries):
    """Build a synthetic zip/jar artifact in-memory and return its bytes."""
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        for name, data in entries:
            z.writestr(name, data)
    return buf.getvalue()


def write_artifact(directory, name, entries):
    path = Path(directory) / name
    path.write_bytes(make_zip(entries))
    return path


class PackagedClassesSmsProofTests(unittest.TestCase):
    def test_base_mode_fails_on_smsinbound_class(self):
        # Base/default ceiling is 0 for all families (including the new SMS
        # proof roots). A synthetic artifact containing an smsinbound class
        # must be rejected.
        with tempfile.TemporaryDirectory() as d:
            artifact = write_artifact(d, "base.apk", [
                ("classes.dex", b"placeholder"),
                ("org/evensteven/smsinbound/InboundSmsAssembly.class", b""),
            ])
            result = guard.check(artifact)
        self.assertEqual(result["families"]["smsinbound"]["total"], 1)
        self.assertTrue(result["families"]["smsinbound"]["over"])
        self.assertTrue(any("smsinbound" in v for v in result["violations"]))
        # Existing engine families remain clean/unaffected.
        self.assertEqual(result["families"]["linphone"]["total"], 0)
        self.assertEqual(result["families"]["baresip"]["total"], 0)
        self.assertEqual(result["families"]["tailscale-bridge"]["total"], 0)

    def test_base_mode_passes_on_clean_artifact(self):
        with tempfile.TemporaryDirectory() as d:
            artifact = write_artifact(d, "base.apk", [
                ("classes.dex", b"placeholder"),
                ("org/evensteven/phone/MainActivity.class", b""),
            ])
            result = guard.check(artifact)
        self.assertEqual(result["violations"], [])
        for family in ("linphone", "baresip", "tailscale-bridge",
                       "smsinbound", "smsprovider"):
            entry = result["families"][family]
            self.assertEqual(entry["total"], 0)
            self.assertEqual(entry["ceiling"], 0)
            self.assertFalse(entry["over"])

    def test_base_mode_fails_on_libgojni_native(self):
        # Issue #23: the tailscale-bridge family also counts the gomobile
        # native payload name, so an AAR-less artifact check rejects any
        # stray libgojni.so at the default ceiling 0.
        with tempfile.TemporaryDirectory() as d:
            artifact = write_artifact(d, "base.apk", [
                ("classes.dex", b"placeholder"),
                ("lib/arm64-v8a/libgojni.so", b""),
            ])
            result = guard.check(artifact)
        self.assertEqual(result["families"]["tailscale-bridge"]["total"], 1)
        self.assertTrue(result["families"]["tailscale-bridge"]["over"])
        self.assertTrue(any("tailscale-bridge" in v for v in result["violations"]))

    def test_non_base_mode_preserves_behavior_for_new_roots(self):
        # Existing mode semantics: per-family ceilings are overrideable via
        # --ceiling (the only "mode" knob). Raising a family's ceiling is the
        # non-base/experiment path; it must keep working for the new SMS roots
        # without any new flag.
        with tempfile.TemporaryDirectory() as d:
            artifact = write_artifact(d, "feature.apk", [
                ("classes.dex", b"placeholder"),
                ("org/evensteven/smsinbound/InboundSmsAssembly.class", b""),
                ("org/evensteven/smsprovider/SmsProviderBoundary.class", b""),
            ])
            # Default/base mode: fails.
            base = guard.check(artifact)
            self.assertTrue(any("smsinbound" in v for v in base["violations"]))
            self.assertTrue(any("smsprovider" in v for v in base["violations"]))

            # Non-base mode (explicit ceiling override): preserved behavior.
            relaxed = guard.check(artifact, ceilings={
                "smsinbound": 10,
                "smsprovider": 10,
            })
        self.assertEqual(relaxed["violations"], [])
        self.assertEqual(relaxed["families"]["smsinbound"]["total"], 1)
        self.assertEqual(relaxed["families"]["smsinbound"]["ceiling"], 10)
        self.assertFalse(relaxed["families"]["smsinbound"]["over"])
        self.assertEqual(relaxed["families"]["smsprovider"]["total"], 1)
        self.assertEqual(relaxed["families"]["smsprovider"]["ceiling"], 10)
        self.assertFalse(relaxed["families"]["smsprovider"]["over"])


if __name__ == "__main__":
    unittest.main()
