"""Issue #1186: pin the honest codec-offering outcome.

The pinned Linphone SDK 5.4.129 does not register the vendored libmsamr.so
(no public plugin-load/register API; setting mspluginsDir is not enough), so
AMR/AMR-WB must not be advertised or offered. The settings list is the
engine's filtered core list; the filter/ABI/variant rule and the
registered-but-disabled enablement live in :core-model as pure, tested code.
Style follows test_feature_flags.py: mutation cases run on in-memory copies
of the real source and must genuinely fail `problems`.
"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ENGINE = (
    ROOT
    / "engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"
)
OFFERING = (
    ROOT
    / "core-model/src/main/kotlin/org/evensteven/phone/model/AudioCodecOffering.kt"
)
SETTINGS = (
    ROOT
    / "app/src/main/java/org/evensteven/phone/ui/settings/LinesAndSettingsSheet.kt"
)
MAIN_ACTIVITY = (
    ROOT
    / "app/src/main/java/org/evensteven/phone/ui/MainActivity.kt"
)
COORDINATOR = (
    ROOT
    / "app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"
)
README = ROOT / "README.md"


def active_line_position(text: str, needle: str) -> int:
    """Position of an uncommented line containing needle, or -1."""
    offset = 0
    for line in text.splitlines(keepends=True):
        if needle in line.split("//", 1)[0]:
            return offset
        offset += len(line)
    return -1


CREATION_CALL = re.compile(r"factory\.createCore(?:WithConfig)?\(")


def uncommented_offsets(text: str, pattern: re.Pattern) -> list:
    """Byte offsets of uncommented regex matches, in file order."""
    offsets = []
    offset = 0
    for line in text.splitlines(keepends=True):
        code = line.split("//", 1)[0]
        for match in pattern.finditer(code):
            offsets.append(offset + match.start())
        offset += len(line)
    return offsets


def first_creation(text: str) -> int:
    """Byte offset of the first uncommented core-creation call, or -1.

    Recognizes both creation shapes (#1241 case-split): createCoreWithConfig
    (monOff branch) and createCore (else branch). Commented occurrences are
    ignored so a doc mention can never masquerade as the creation point.
    """
    offsets = uncommented_offsets(text, CREATION_CALL)
    return min(offsets) if offsets else -1


def problems(engine, offering, settings, main_activity, coordinator, readme):
    out = []
    # 1. The single settings-list construction point applies the filter.
    if "AudioCodecOffering.filterForBuild(coreAudioCodecs(), audioCodecBuildProfile())" not in engine:
        out.append("LinphoneEngine.getAudioCodecs does not apply AudioCodecOffering.filterForBuild")
    if "fun audioCodecBuildProfile()" not in engine:
        out.append("LinphoneEngine has no audioCodecBuildProfile() for ABI/variant")
    if "fun coreAudioCodecs()" not in engine:
        out.append("LinphoneEngine has no coreAudioCodecs() registration source")
    # 2. The AMR-enable block stays, but is documented dormant-until-loaded.
    if "Enable AMR-WB / AMR-NB when the msamr plugin is loaded" not in engine:
        out.append("AMR enable block comment missing")
    if "DORMANT-UNTIL-LOADED" not in engine:
        out.append("AMR enable block not documented as dormant-until-loaded")
    if "libmsamr.so not registered by the pinned SDK 5.4.129" not in engine:
        out.append("AMR dormant reason (SDK 5.4.129 does not register libmsamr.so) not logged/documented")
    # 3. Load wiring: mspluginsDir still set before core creation on every
    #    path (#1241 case-split: the monOff branch creates via
    #    createCoreWithConfig, the else branch via createCore), and no
    #    unverified load/register call added (H1: no public load API).
    msplugins_pos = active_line_position(engine, "factory.mspluginsDir = nativeLibDir")
    create_pos = first_creation(engine)
    if msplugins_pos < 0 or create_pos < 0 or not (msplugins_pos < create_pos):
        out.append("mspluginsDir is not set before createCore")
    # #1241 case-split: with an if/else creation split, one assignment parked
    # inside a branch leaves the other path without mspluginsDir before its
    # creation. Honest wiring is before the if header (unconditional, runs on
    # every path) or one assignment per branch ahead of that branch's call.
    if_headers = [o for o in uncommented_offsets(engine, re.compile(r"core\s*=\s*if\b")) if o < create_pos]
    split_shape = bool(uncommented_offsets(engine, re.compile(r"factory\.createCoreWithConfig\("))) and \
        bool(uncommented_offsets(engine, re.compile(r"factory\.createCore\(")))
    if split_shape and if_headers and msplugins_pos >= 0 and msplugins_pos > if_headers[-1]:
        assigned = sum(
            1 for line in engine.splitlines()
            if "factory.mspluginsDir = nativeLibDir" in line.split("//", 1)[0]
        )
        if assigned < 2:
            out.append("mspluginsDir is not set before createCore")
    if re.search(r"loadPlugin|registerPlugin|loadLibrary\(\s*[\"']msamr", engine):
        out.append("unverified plugin load/register call added to the engine")
    # 4. Settings boundary: the dialog loads the coordinator's filtered list.
    if "Issue #1186: returns the build-filtered speech codec list from the engine" not in settings:
        out.append("settings parameter not documented as the build-filtered engine list")
    if "Issue #1186: the list is already build-filtered by the engine" not in settings:
        out.append("settings call site not documented as consuming the filtered list")
    if "onLoadAudioCodecs = { app.callCoordinator.getSipAudioCodecs() }" not in main_activity:
        out.append("MainActivity no longer loads codecs through the coordinator")
    if "return eng.getAudioCodecs()" not in coordinator:
        out.append("coordinator no longer returns the engine codec list")
    # 5. The pure policy encodes the ABI/variant rule and optional enablement.
    for needle in (
        "fun filterForBuild",
        "fun enableRegisteredButDisabled",
        "fun hidesAmr",
        "AMR_PLUGIN_ABIS",
        "isOptionalCodec",
        "profile.fdroidWithoutAmr",
    ):
        if needle not in offering:
            out.append(f"AudioCodecOffering.kt missing {needle!r}")
    # 6. README no longer advertises AMR as an offered codec.
    if "Audio Codec Manager + AMR-NB / AMR-WB" in readme:
        out.append("README still advertises AMR-NB/AMR-WB as a toggleable codec")
    if "does not register it" not in readme or "not offered" not in readme:
        out.append("README no longer states that AMR is not offered")
    return out


class CodecOfferingWiring(unittest.TestCase):
    def setUp(self):
        self.engine = ENGINE.read_text()
        self.offering = OFFERING.read_text()
        self.settings = SETTINGS.read_text()
        self.main_activity = MAIN_ACTIVITY.read_text()
        self.coordinator = COORDINATOR.read_text()
        self.readme = README.read_text()

    def test_real_tree_wiring_ok(self):
        self.assertEqual(
            problems(
                self.engine,
                self.offering,
                self.settings,
                self.main_activity,
                self.coordinator,
                self.readme,
            ),
            [],
        )

    def test_missing_filter_call_fails(self):
        mutated = self.engine.replace(
            "AudioCodecOffering.filterForBuild(coreAudioCodecs(), audioCodecBuildProfile())",
            "coreAudioCodecs()",
        )
        self.assertNotEqual(mutated, self.engine)
        found = problems(
            mutated,
            self.offering,
            self.settings,
            self.main_activity,
            self.coordinator,
            self.readme,
        )
        self.assertTrue(any("filterForBuild" in p for p in found), found)

    def test_unremoved_dormant_documentation_fails(self):
        mutated = self.engine.replace("DORMANT-UNTIL-LOADED", "ENABLE AMR")
        self.assertNotEqual(mutated, self.engine)
        found = problems(
            mutated,
            self.offering,
            self.settings,
            self.main_activity,
            self.coordinator,
            self.readme,
        )
        self.assertTrue(any("dormant" in p for p in found), found)

    def test_moved_plugins_dir_fails(self):
        mutated = self.engine.replace(
            "factory.mspluginsDir = nativeLibDir",
            "// factory.mspluginsDir = nativeLibDir",
        )
        self.assertNotEqual(mutated, self.engine)
        found = problems(
            mutated,
            self.offering,
            self.settings,
            self.main_activity,
            self.coordinator,
            self.readme,
        )
        self.assertTrue(any("mspluginsDir" in p for p in found), found)

    def test_added_load_call_fails(self):
        mutated = self.engine.replace(
            "factory.createCore(null, null, context.applicationContext)",
            "System.loadLibrary(\"msamr\")\n            factory.createCore(null, null, context.applicationContext)",
        )
        self.assertNotEqual(mutated, self.engine)
        found = problems(
            mutated,
            self.offering,
            self.settings,
            self.main_activity,
            self.coordinator,
            self.readme,
        )
        self.assertTrue(any("load/register" in p for p in found), found)

    def test_settings_boundary_bypass_fails(self):
        mutated = self.main_activity.replace(
            "onLoadAudioCodecs = { app.callCoordinator.getSipAudioCodecs() }",
            "onLoadAudioCodecs = { emptyList() }",
        )
        self.assertNotEqual(mutated, self.main_activity)
        found = problems(
            self.engine,
            self.offering,
            self.settings,
            mutated,
            self.coordinator,
            self.readme,
        )
        self.assertTrue(any("MainActivity no longer" in p for p in found), found)

    def test_readme_advertising_fails(self):
        mutated = self.readme.replace(
            "- **Audio Codec Manager:**",
            "- **Audio Codec Manager + AMR-NB / AMR-WB:**",
            1,
        )
        self.assertNotEqual(mutated, self.readme)
        found = problems(
            self.engine,
            self.offering,
            self.settings,
            self.main_activity,
            self.coordinator,
            mutated,
        )
        self.assertTrue(any("README still advertises" in p for p in found), found)


if __name__ == "__main__":
    unittest.main()