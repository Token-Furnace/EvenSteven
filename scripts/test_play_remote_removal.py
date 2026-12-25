"""Source pins: the Play variant carries no remote-control code (lane task).

The Play bundle (-PplayShip=true) compiles the no-op seam replacements in
src/remoteControlStub; every other build compiles the full implementation
(src/remoteControlFull). These pins guard the wiring so a rebase cannot
silently re-expose org.evensteven.phone.remote / org.evensteven.remotecontrol
in the Play dex (absence is proven on the AAB itself by the lane proof).
"""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app"
FEATURE_API = ROOT / "feature-api"


class PlayRemoteRemoval(unittest.TestCase):
    def test_app_gate_wiring(self):
        gradle = (APP / "build.gradle.kts").read_text()
        self.assertIn('java.srcDir("src/remoteControlStub/java")', gradle)
        self.assertIn('java.srcDir("src/remoteControlFull/java")', gradle)
        self.assertIn("if (playShip) {", gradle)
        stub = APP / "src/remoteControlStub/java/org/evensteven/phone/rcseam/AppSeamStubs.kt"
        self.assertTrue(stub.is_file(), "Play stub seam missing")
        full = APP / "src/remoteControlFull/java/org/evensteven/phone/remote/RemoteControlAppServer.kt"
        self.assertTrue(full.is_file(), "full remote-control sources moved out of main")

    def test_feature_api_gate_wiring(self):
        gradle = (FEATURE_API / "build.gradle.kts").read_text()
        self.assertIn('kotlin.srcDir("src/remoteControlStub/kotlin")', gradle)
        self.assertIn('kotlin.srcDir("src/remoteControlFull/kotlin")', gradle)
        stub = FEATURE_API / "src/remoteControlStub/kotlin/org/evensteven/phone/rcseam"
        self.assertTrue(stub.is_dir(), "feature-api Play stub seam missing")
        full = FEATURE_API / "src/remoteControlFull/kotlin/org/evensteven/remotecontrol/RemoteControlTransport.kt"
        self.assertTrue(full.is_file(), "remotecontrol core moved out of src/main")

    def test_main_sources_severed_from_remote_packages(self):
        for base in (APP / "src/main", ROOT / "ui/src/main"):
            for p in base.rglob("*.kt"):
                text = p.read_text(errors="ignore")
                self.assertNotIn("import org.evensteven.phone.remote", text, str(p))
                self.assertNotIn("import org.evensteven.remotecontrol", text, str(p))
                self.assertNotIn("org.evensteven.phone.remote.", text, str(p))
                self.assertNotIn("org.evensteven.remotecontrol.", text, str(p))

    def test_stub_trees_carry_no_remote_control_names(self):
        def code_only(text):
            text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
            return "\n".join(
                line for line in text.splitlines() if not line.strip().startswith("//")
            )

        banned = ("RemoteControlAppServer", "org.evensteven.phone.remote", "org.evensteven.remotecontrol")
        for stub_root in (APP / "src/remoteControlStub", FEATURE_API / "src/remoteControlStub"):
            for p in stub_root.rglob("*.kt"):
                text = code_only(p.read_text(errors="ignore"))
                for token in banned:
                    self.assertNotIn(token, text, f"{p} carries {token}")

    def test_settings_row_gated(self):
        stub = APP / "src/remoteControlStub/java/org/evensteven/phone/rcseam/SettingsRowStub.kt"
        self.assertTrue(stub.is_file())
        text = stub.read_text()
        self.assertIn("fun LazyListScope.rcSettingsRow(", text)
        full = APP / "src/remoteControlFull/java/org/evensteven/phone/rcseam/SettingsRow.kt"
        self.assertIn('item(key = "remote_control"', full.read_text())
        sheet = APP / "src/main/java/org/evensteven/phone/ui/settings/LinesAndSettingsSheet.kt"
        self.assertIn("rcSettingsRow(sessionSeam = sessionSeam", sheet.read_text())
