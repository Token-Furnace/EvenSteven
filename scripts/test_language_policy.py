"""Check the Android language inventory and publishing policy together."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "app/src/main/res"
STORE = ROOT / "fastlane/metadata/android"


def locales():
    return [e.attrib["{http://schemas.android.com/apk/res/android}name"]
            for e in ET.parse(RES / "xml/locales_config.xml").getroot()]


class LanguagePolicy(unittest.TestCase):
    def test_resources_match_advertised_locales(self):
        tags = locales()
        self.assertEqual(tags, ["en"] + sorted(set(tags) - {"en"}))
        folders = {"values-" + tag.replace("-", "-r") for tag in tags[1:]}
        if "values-he" in folders:
            folders.remove("values-he")
            folders.add("values-iw")
        self.assertEqual({"values"} | folders,
                         {p.parent.name for p in RES.glob("values*/strings.xml")})

    def test_listing_is_english_only_or_complete(self):
        dirs = {p.name for p in STORE.iterdir() if p.is_dir()}
        self.assertIn("en-US", dirs)
        if dirs == {"en-US"}:
            return
        tags = set(locales())
        self.assertEqual(tags, {d if d in tags else d.split("-")[0] for d in dirs})
        def files(folder):
            return {p.relative_to(folder) for p in folder.rglob("*.txt")
                    if p.read_text(encoding="utf-8").strip()}
        for d in dirs:
            self.assertEqual(files(STORE / "en-US"), files(STORE / d), d)
