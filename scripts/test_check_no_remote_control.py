"""Tests for check_no_remote_control.py (release remote-control guard).

Synthetic archives only: a clean DEX passes, a DEX/resource carrying any
token from the checker's single list fails, and unreadable inputs are
errors (exit 2), never passes. The debug positive control is the dirty
case; CI additionally runs the real checker on a built debug APK.
"""

import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import check_no_remote_control as guard  # noqa: E402


def _zip(path, entries):
    with zipfile.ZipFile(path, "w") as zf:
        for name, data in entries.items():
            zf.writestr(name, data)
    return path


class CheckNoRemoteControlTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_clean_apk_passes(self):
        apk = _zip(self.dir / "clean.apk", {
            "classes.dex": b"Lorg/evensteven/phone/MainActivity;\x00hello",
            "resources.arsc": b"app_name\x00EvenSteven",
            "AndroidManifest.xml": b"\x03\x00\x08\x00",
        })
        self.assertEqual(guard.check(apk), [])
        self.assertEqual(guard.main([str(apk)]), 0)

    def test_dirty_dex_class_fails(self):
        apk = _zip(self.dir / "dirty.apk", {
            "classes.dex": b"Lorg/evensteven/phone/remote/RemoteControlAppServer;\x00",
        })
        self.assertNotEqual(guard.check(apk), [])
        self.assertEqual(guard.main([str(apk)]), 1)

    def test_dirty_resource_string_fails(self):
        apk = _zip(self.dir / "dirty-res.apk", {
            "classes.dex": b"clean",
            "resources.arsc": b"remote_control_banner\x00REMOTE CONTROL",
        })
        self.assertEqual(guard.main([str(apk)]), 1)

    def test_dirty_method_name_fails(self):
        apk = _zip(self.dir / "dirty-method.apk", {
            "classes.dex": b"ensureRemoteControlRelay\x00stopLabRelay",
        })
        self.assertEqual(guard.main([str(apk)]), 1)

    def test_aab_layout_is_scanned(self):
        aab = _zip(self.dir / "dirty.aab", {
            "base/dex/classes.dex": b"Lorg/evensteven/remotecontrol/RemoteControlPipeline;",
            "base/resources.pb": b"clean",
        })
        self.assertEqual(guard.main([str(aab)]), 1)

    def test_visual_voicemail_off_apk_passes(self):
        apk = _zip(self.dir / "ordinary.apk", {
            "classes.dex": b"Lorg/evensteven/phone/MainActivity;\x00ordinary mailbox",
            "resources.arsc": b"app_name\x00EvenSteven",
            "AndroidManifest.xml": b"android.permission.INTERNET",
        })
        self.assertEqual(guard.main(["--no-visual-voicemail", str(apk)]), 0)

    def test_visual_voicemail_class_leak_fails(self):
        apk = _zip(self.dir / "vvm-class.apk", {
            "classes.dex": b"Lorg/evensteven/phone/voicemail/VisualVoicemail;",
        })
        self.assertEqual(guard.main(["--no-visual-voicemail", str(apk)]), 1)

    def test_visual_voicemail_resource_leak_fails(self):
        apk = _zip(self.dir / "vvm-resource.apk", {
            "classes.dex": b"clean",
            "resources.arsc": b"vvm_notice_text\x00Visual voicemail",
        })
        self.assertEqual(guard.main(["--no-visual-voicemail", str(apk)]), 1)

    def test_visual_voicemail_component_and_permission_leaks_fail_in_aab(self):
        aab = _zip(self.dir / "vvm-components.aab", {
            "base/dex/classes.dex": b"clean",
            "base/manifest/AndroidManifest.xml": (
                b".voicemail.CarrierVoicemailService\x00"
            ),
        })
        self.assertEqual(guard.main(["--no-visual-voicemail", str(aab)]), 1)

    def test_visual_voicemail_permission_leak_fails_in_apk_manifest(self):
        apk = _zip(self.dir / "vvm-permission.apk", {
            "classes.dex": b"clean",
            "AndroidManifest.xml": "android.permission.BIND_VISUAL_VOICEMAIL_SERVICE".encode("utf-16-le"),
        })
        self.assertEqual(guard.main(["--no-visual-voicemail", str(apk)]), 1)

    def test_visual_voicemail_activity_component_leak_fails(self):
        apk = _zip(self.dir / "vvm-activity.apk", {
            "classes.dex": b"clean",
            "AndroidManifest.xml": b".voicemail.VoicemailActivity",
        })
        self.assertEqual(guard.main(["--no-visual-voicemail", str(apk)]), 1)

    def test_second_dex_is_scanned(self):
        apk = _zip(self.dir / "dirty2.apk", {
            "classes.dex": b"clean",
            "classes2.dex": b"Lorg/evensteven/phone/ui/seam/RemoteControlKillSwitch;",
        })
        self.assertEqual(guard.main([str(apk)]), 1)

    def test_native_library_with_listener_fails(self):
        for token in guard.NATIVE_TOKENS:
            apk = _zip(self.dir / "native.apk", {
                "classes.dex": b"clean",
                "lib/arm64-v8a/libgojni.so": b"\x7fELF\x00" + token + b"\x00",
            })
            self.assertEqual(guard.main([str(apk)]), 1)

    def test_native_library_without_listener_passes(self):
        apk = _zip(self.dir / "clean-native.apk", {
            "classes.dex": b"clean",
            "lib/arm64-v8a/libgojni.so": b"\x7fELF\x00ensureSipRelay\x00",
        })
        self.assertEqual(guard.main([str(apk)]), 0)

    def test_neutral_lab_names_pass(self):
        apk = _zip(self.dir / "clean-lab.apk", {
            "classes.dex": b"Lorg/evensteven/phone/labcontrol/LabControl;"
                            b"ensureLabRelay\x00lab relay",
        })
        self.assertEqual(guard.main([str(apk)]), 0)

    def test_missing_artifact_is_error_not_pass(self):
        self.assertEqual(guard.main([str(self.dir / "nope.apk")]), 2)

    def test_no_dex_is_error_not_pass(self):
        apk = _zip(self.dir / "nodex.apk", {"resources.arsc": b"clean"})
        self.assertEqual(guard.main([str(apk)]), 2)

    def test_not_a_zip_is_error_not_pass(self):
        bad = self.dir / "bad.apk"
        bad.write_bytes(b"this is not a zip")
        self.assertEqual(guard.main([str(bad)]), 2)


if __name__ == "__main__":
    unittest.main()
