"""Regression test for issue #1505: default phone app card wording.

The subtitle must use the approved wording "Needed for calls on your SIM"
and must not mention "Pixel" or "GSM" on non-Pixel phones, in every
translated locale. The remote UI catalog mirrors the English copy.
"""
from pathlib import Path
import json
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "app/src/main/res"
CATALOG = ROOT / "docs/remote-api/partials/notifications-onboarding-screening.json"
APPROVED_EN = "Needed for calls on your SIM"


def subtitles():
    result = {}
    for path in sorted(RES.glob("values*/strings.xml")):
        root = ET.parse(path).getroot()
        for node in root.findall("string"):
            if node.attrib.get("name") == "default_dialer_subtitle":
                result[path.parent.name] = node.text or ""
    return result


class DefaultDialerWordingTest(unittest.TestCase):
    def test_english_uses_approved_wording(self):
        self.assertEqual(subtitles().get("values"), APPROVED_EN)

    def test_every_locale_is_present_and_has_no_pixel_or_gsm_wording(self):
        values = subtitles()
        locales = {p.parent.name for p in RES.glob("values*/strings.xml")}
        self.assertEqual(set(values), locales)
        for folder, text in sorted(values.items()):
            self.assertTrue(text.strip(), folder)
            self.assertNotRegex(text, re.compile(r"pixel|gsm", re.IGNORECASE),
                                f"{folder} still mentions Pixel/GSM: {text!r}")

    def test_ui_catalog_mirrors_approved_copy(self):
        data = json.loads(CATALOG.read_text(encoding="utf-8"))
        texts = []
        for entry in data.get("entries", []):
            label = entry.get("label") or {}
            text = label.get("text") or ""
            if "default_dialer_subtitle" in (label.get("stringResource") or ""):
                texts.append((entry.get("id"), text))
        self.assertEqual(
            [eid for eid, _ in texts],
            ["role_default_dialer_main_banner", "role_default_dialer_settings_banner"],
        )
        for eid, text in texts:
            self.assertIn(APPROVED_EN, text, eid)
            self.assertNotIn("Pixel call screen", text, eid)


if __name__ == "__main__":
    unittest.main()
