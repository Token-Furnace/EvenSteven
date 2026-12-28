"""Static pairing checks for the #23 tailscale CI selector (android-ci.yml).

The workflow env table (TS_STANDARD / TS_FDROID, default bundled) must drive
every standard/fdroid leg consistently: gradle property, distribution env,
and require/forbid verifier flags. Textual assertions in the style of
fdroid_checks' CI pins; behavior is proven by the script test suites and
builder legs, this file only guards wiring drift.
"""

import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CI = (ROOT / ".github/workflows/android-ci.yml").read_text(encoding="utf-8")


class CiTailscaleMatrixTests(unittest.TestCase):
    def test_selector_defaults_bundled(self):
        self.assertIn("TS_STANDARD: bundled", CI)
        self.assertIn("TS_FDROID: bundled", CI)

    def test_standard_gradle_legs_carry_property_conditional(self):
        snippet = '[ "$TS_STANDARD" = aarless ]'
        self.assertGreaterEqual(CI.count(snippet), 5)
        self.assertIn("-PwithoutEmbeddedTailscale=true", CI)

    def test_fdroid_gradle_leg_carries_property_conditional(self):
        self.assertIn('[ "$TS_FDROID" = aarless ]', CI)

    def test_gojni_mode_conditionals(self):
        self.assertIn('GOJNI_MODE="--forbid-lib"', CI)
        self.assertIn('GOJNI_MODE="--require-lib"', CI)
        # Both verifier invocations share the conditional mode variable.
        self.assertGreaterEqual(CI.count("$GOJNI_MODE"), 3)

    def test_distribution_env_wrappers_paired(self):
        self.assertIn(
            'WITHOUT_EMBEDDED_TAILSCALE=$([ "$TS_STANDARD" = aarless ]', CI)
        self.assertIn(
            'WITHOUT_EMBEDDED_TAILSCALE=$([ "$TS_FDROID" = aarless ]', CI)

    def test_base_inventory_forbid_only_when_aarless(self):
        self.assertIn("--forbid-embedded", CI)
        self.assertIn("--ceiling tailscale-bridge=0", CI)


if __name__ == "__main__":
    unittest.main()
