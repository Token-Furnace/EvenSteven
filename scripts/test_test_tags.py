import shutil
import tempfile
import unittest
from pathlib import Path

import check_test_tags

ROOT = Path(__file__).resolve().parent.parent
TILE = "app/src/main/java/org/evensteven/phone/ui/incall/InCallControlTile.kt"
SHARED = "app/src/main/java/org/evensteven/phone/ui/settings/SettingsSharedUi.kt"


def write(root: Path, rel: str, text: str) -> None:
    path = root / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


class TestTagsGuard(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        # Minimal clean tree: both component/registry files compliant.
        write(
            self.tmp, TILE,
            "fun Tile(testTag: String? = null) {\n"
            "    Box(Modifier.clickable().testTag(testTag ?: \"x\"))\n"
            "}\n",
        )
        write(
            self.tmp, SHARED,
            "fun Row(testTag: String? = null) {\n"
            "    Switch(checked = true, modifier = Modifier.testTag(testTag ?: \"y\"))\n"
            "}\n",
        )

    def scan(self):
        return check_test_tags.scan(self.tmp)

    def test_clean_tree_passes(self):
        self.assertEqual([], self.scan())

    def test_duplicate_tag_fails(self):
        write(self.tmp, "app/src/main/java/org/evensteven/phone/ui/Other.kt",
              'val a = Modifier.testTag("nav_home")\nval b = Modifier.testTag("nav_home")\n')
        findings = self.scan()
        self.assertTrue(any("duplicate-tag" in f for f in findings), findings)

    def test_bad_format_fails(self):
        write(self.tmp, "app/src/main/java/org/evensteven/phone/ui/Other.kt",
              'val a = Modifier.testTag("NavHome")\n')
        findings = self.scan()
        self.assertTrue(any("tag-format" in f for f in findings), findings)

    def test_component_without_param_fails(self):
        write(self.tmp, TILE, "fun Tile() { Box(Modifier.clickable()) }\n")
        findings = self.scan()
        self.assertTrue(any("component-tag-param" in f for f in findings), findings)
        self.assertTrue(any("registry-untagged" in f for f in findings), findings)

    def test_registry_untagged_switch_fails(self):
        write(self.tmp, SHARED,
              "fun Row(testTag: String? = null) {\n"
              "    Switch(checked = true, modifier = Modifier.testTag(testTag ?: \"y\"))\n"
              "    Switch(checked = false)\n"
              "}\n")
        findings = self.scan()
        self.assertTrue(any("registry-untagged" in f for f in findings), findings)

    def test_real_tree_passes(self):
        self.assertEqual([], check_test_tags.scan(ROOT))


if __name__ == "__main__":
    unittest.main()
