"""Runtime capability flag wiring for issue #24 F2.

Pins that app/build.gradle.kts publishes the existing Gradle vals as
BuildConfig booleans (sourced from the vals, never hardcoded literals),
that the pure feature-api provider stays Android-free, and that
LinphoneEngine surfaces the AMR-omitted state. Style follows
test_play_policy.py; mutation cases run on in-memory copies of the
real gradle/provider text and must genuinely fail `problems`.
"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
APP_GRADLE = ROOT / "app/build.gradle.kts"
PROVIDER = (
    ROOT
    / "feature-api/src/main/kotlin/org/evensteven/feature/BundledFeatures.kt"
)
ENGINE = (
    ROOT
    / "engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"
)

# (BuildConfig field, Gradle val, Gradle property it is read from)
FLAGS = (
    ("FDROID_WITHOUT_AMR", "fdroidWithoutAmr", "fdroidWithoutAmr"),
    ("SMS_ROLE_PROOF", "smsRoleProof", "smsRoleProof"),
    ("WITHOUT_EMBEDDED_TAILSCALE", "withoutEmbeddedTailscale", "withoutEmbeddedTailscale"),
)


def problems(gradle: str, provider: str):
    """Return wiring problems for the given gradle/provider texts."""
    out = []
    version_pos = gradle.find("versionName =")
    for field, val, prop in FLAGS:
        if not re.search(
            rf'val\s+{val}\s*=\s*providers\.gradleProperty\("{prop}"\)', gradle
        ):
            out.append(f"missing Gradle val {val} from property {prop}")
        # Greedy (.+) up to the last ')' on the line: the sourcing
        # expression itself ends in .toString(), so a non-greedy
        # capture would stop at the inner paren.
        m = re.search(
            rf'(?m)^[^\n]*buildConfigField\("boolean",\s*"{field}",\s*(.+)\)\s*$',
            gradle,
        )
        if m is None:
            out.append(f"missing BuildConfig field {field}")
            continue
        expr = m.group(1).strip()
        if expr != f"{val}.toString()":
            out.append(f"BuildConfig {field} not sourced from {val}: {expr!r}")
        if version_pos >= 0 and m.start() < version_pos:
            out.append(f"BuildConfig {field} not in defaultConfig (after versionName)")
    if re.search(r"(?m)^import\s+(?:android\.|androidx\.|java\.sql\.)", provider):
        out.append("provider imports Android/AndroidX/java.sql")
    if "enum class OptionalFeature" not in provider or "AMR_CODEC" not in provider:
        out.append("provider missing OptionalFeature.AMR_CODEC")
    if "object BundledFeatures" not in provider:
        out.append("provider missing object BundledFeatures")
    return out


class FeatureFlags(unittest.TestCase):
    def setUp(self):
        self.gradle = APP_GRADLE.read_text()
        self.provider = PROVIDER.read_text()

    def test_real_tree_wiring_ok(self):
        self.assertEqual(problems(self.gradle, self.provider), [])

    def test_engine_surfaces_amr_omission(self):
        engine = ENGINE.read_text()
        # #22 seam pin (ccpump #813 c3): the engine must feed its injected
        # fdroidWithoutAmr field into BundledFeatures; the old
        # BuildConfig.FDROID_WITHOUT_AMR literal only matched a log string.
        self.assertIn("fdroidWithoutAmr = fdroidWithoutAmr,", engine)
        self.assertIn("smsRoleProof = smsRoleProof", engine)
        self.assertIn("BundledFeatures.bundledFeatures", engine)
        self.assertIn("AMR omitted (fdroidWithoutAmr)", engine)

    def test_hardcoded_false_amr_field_fails(self):
        mutated = self.gradle.replace("fdroidWithoutAmr.toString()", "false")
        self.assertNotEqual(mutated, self.gradle)
        found = problems(mutated, self.provider)
        self.assertTrue(found, "hardcoded false must fail the guard")
        self.assertTrue(any("FDROID_WITHOUT_AMR" in p for p in found), found)

    def test_hardcoded_false_tailscale_field_fails(self):
        mutated = self.gradle.replace("withoutEmbeddedTailscale.toString()", "false")
        self.assertNotEqual(mutated, self.gradle)
        found = problems(mutated, self.provider)
        self.assertTrue(found, "hardcoded false must fail the guard")
        self.assertTrue(any("WITHOUT_EMBEDDED_TAILSCALE" in p for p in found), found)

    def test_hardcoded_false_sms_field_fails(self):
        mutated = self.gradle.replace("smsRoleProof.toString()", "false")
        self.assertNotEqual(mutated, self.gradle)
        found = problems(mutated, self.provider)
        self.assertTrue(found, "hardcoded false must fail the guard")
        self.assertTrue(any("SMS_ROLE_PROOF" in p for p in found), found)

    def test_missing_amr_field_fails(self):
        mutated = re.sub(
            r'(?m)^[^\n]*buildConfigField\("boolean",\s*"FDROID_WITHOUT_AMR"[^\n]*\n',
            "",
            self.gradle,
        )
        self.assertNotEqual(mutated, self.gradle)
        found = problems(mutated, self.provider)
        self.assertTrue(any("FDROID_WITHOUT_AMR" in p for p in found), found)

    def test_property_rename_fails(self):
        mutated = self.gradle.replace(
            'gradleProperty("fdroidWithoutAmr")', 'gradleProperty("fdroidWithoutAMR")'
        )
        self.assertNotEqual(mutated, self.gradle)
        found = problems(mutated, self.provider)
        self.assertTrue(any("fdroidWithoutAmr" in p for p in found), found)

    def test_android_import_in_provider_fails(self):
        mutated = self.provider + "\nimport android.os.Build\n"
        found = problems(self.gradle, mutated)
        self.assertTrue(found, "Android import in provider must fail the guard")
        self.assertTrue(any("Android" in p for p in found), found)


if __name__ == "__main__":
    unittest.main(verbosity=2)
