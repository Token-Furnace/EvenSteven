"""Tests for check_sip_api.py (#16 slice 1).

Hermetic: tempfile copies of the real settings, Gradle and sip sources are
mutated only inside the copy; the real tree is also checked read-only.
"""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
CHK = HERE / "check_sip_api.py"
sys.path.insert(0, str(HERE))
import check_sip_api as sipapi  # noqa: E402

SELECTION = "sip-api/src/main/kotlin/org/evensteven/phone/sip/EngineSelection.kt"


def copy_tree(dest):
    dest = Path(dest)
    for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / rel, target)
    shutil.copytree(ROOT / "sip-api", dest / "sip-api")
    shutil.copytree(
        ROOT / "app/src/main/java/org/evensteven/phone/sip",
        dest / "app/src/main/java/org/evensteven/phone/sip",
    )
    return dest


class SipApiBoundary(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = copy_tree(self._tmp.name)

    def assert_problem(self, needle):
        found = sipapi.problems(self.root)
        self.assertTrue(found, "mutation must fail the checker")
        self.assertTrue(any(needle in p for p in found), found)

    def append(self, rel, text):
        p = self.root / rel
        p.write_text(p.read_text() + text)

    def test_real_tree_is_green(self):
        self.assertEqual(sipapi.problems(ROOT), [])

    def test_copied_tree_is_green(self):
        self.assertEqual(sipapi.problems(self.root), [])

    def test_cli_exit_zero_on_real_tree(self):
        r = subprocess.run(
            [sys.executable, "-B", str(CHK), "--root", str(ROOT)],
            capture_output=True,
            text=True,
        )
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("0 violation(s)", r.stdout)

    def test_android_import_fails(self):
        self.append(SELECTION, "\nimport android.os.Build\n")
        self.assert_problem("Android import")

    def test_engine_class_token_fails(self):
        self.append(SELECTION, "\nval leaked = LinphoneEngine\n")
        self.assert_problem("engine reference")

    def test_bare_kind_names_are_not_engine_references(self):
        # SipEngineKind.LINPHONE/BARESIP and the derived log token are data,
        # not dependencies: the unmutated file already carries them and the
        # copied tree is green (covered above); pin the token distinction.
        text = (ROOT / SELECTION).read_text()
        self.assertIn("BARESIP", text)
        self.assertEqual(sipapi.problems(self.root), [])

    def test_app_layer_import_fails(self):
        self.append(SELECTION, "\nimport org.evensteven.phone.service.UnifiedCallCoordinator\n")
        self.assert_problem("app-layer import")

    def test_unwhitelisted_project_dependency_fails(self):
        self.append(
            "sip-api/build.gradle.kts",
            '\ndependencies {\n    implementation(project(":feature-api"))\n}\n',
        )
        self.assert_problem("not whitelisted")

    def test_missing_app_dependency_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace('implementation(project(":sip-api"))', "")
        )
        self.assert_problem(":sip-api")

    def test_missing_settings_include_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(p.read_text().replace('    include(":sip-api")\n', ""))
        self.assert_problem(":sip-api")

    def test_resurrected_moved_type_in_app_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/sip/EngineSelection.kt"
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(
            "package org.evensteven.phone.sip\n\nenum class SipEngineKind { LINPHONE }\n"
        )
        self.assert_problem("moved type still declared in app")

    def test_resurrected_signaling_route_in_app_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/sip/SignalingRoute.kt"
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(
            "package org.evensteven.phone.sip\n\nobject SignalingRoute\n"
        )
        self.assert_problem("moved type still declared in app")

    def test_missing_moved_type_in_sip_api_fails(self):
        p = self.root / SELECTION
        p.write_text(p.read_text().replace(
            "enum class SipEngineKind", "enum class SipEngineKindRemoved"
        ))
        self.assert_problem("sip-api no longer declares SipEngineKind")

    def test_engine_token_in_audio_device_kind_fails(self):
        # #22 retarget: AudioDeviceKind KDoc must not reintroduce the
        # SDK package token into :sip-api (raw-text engine scan).
        self.append(
            "sip-api/src/main/kotlin/org/evensteven/phone/sip/AudioDeviceKind.kt",
            "\n// see org.linphone.core.AudioDevice\n",
        )
        self.assert_problem("engine reference")

    def test_resurrected_audio_device_kind_in_app_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/sip/AudioDeviceKind.kt"
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(
            "package org.evensteven.phone.sip\n\nenum class AudioDeviceKind { UNKNOWN }\n"
        )
        self.assert_problem("moved type still declared in app")


    def test_resurrected_dtmf_policy_in_app_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/sip/DtmfPolicy.kt"
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(
            "package org.evensteven.phone.sip\n\nobject DtmfPolicy\n"
        )
        self.assert_problem("moved type still declared in app")


    def test_resurrected_sip_audio_device_policy_in_app_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/sip/SipAudioDevicePolicy.kt"
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(
            "package org.evensteven.phone.sip\n\nobject SipAudioDevicePolicy\n"
        )
        self.assert_problem("moved type still declared in app")


if __name__ == "__main__":
    unittest.main(verbosity=2)
