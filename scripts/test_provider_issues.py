"""Offline guards for the provider-issues catalogue single source.

Single source: docs/provider-issues/provider-issues.json; the Android app
reads the byte-identical copy app/src/main/assets/provider_issues.json
(Android cannot read the docs/ path at runtime). After editing rows in the
source, refresh the copy byte-for-byte, e.g.
  cp docs/provider-issues/provider-issues.json app/src/main/assets/provider_issues.json
This file fails CI if the copies differ (same pattern as
scripts/test_provider_results_gen.py test_asset_copy_byte_identical_to_source_json).

Run: python3 scripts/test_provider_issues.py
"""

import json
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
SOURCE_JSON = ROOT / "docs/provider-issues/provider-issues.json"
ASSET_JSON = ROOT / "app/src/main/assets/provider_issues.json"


class ProviderIssuesGuardTest(unittest.TestCase):
    def test_asset_copy_byte_identical_to_source_json(self):
        self.assertTrue(SOURCE_JSON.is_file(), "missing " + str(SOURCE_JSON))
        self.assertTrue(ASSET_JSON.is_file(), "missing " + str(ASSET_JSON))
        self.assertEqual(SOURCE_JSON.read_bytes(), ASSET_JSON.read_bytes())

    def test_rows_have_unique_ids(self):
        data = json.loads(SOURCE_JSON.read_text(encoding="utf-8"))
        ids = [row["id"] for row in data["issues"]]
        self.assertEqual(len(ids), len(set(ids)), "duplicate catalogue ids")
        self.assertTrue(ids)


if __name__ == "__main__":
    unittest.main()
