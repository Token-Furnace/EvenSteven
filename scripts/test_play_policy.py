"""Source guardrails. Release review also requires merged artifacts and device tests."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app"
SRC = APP / "src/main/java/org/evensteven/phone"


class PlayPolicy(unittest.TestCase):
    def test_build(self):
        gradle = (APP / "build.gradle.kts").read_text()
        self.assertIn('applicationId = "org.evensteven.phone"', gradle)
        self.assertRegex(gradle, r'targetSdk\s*=\s*(?:3[6-9]|[4-9]\d)\b')
        self.assertNotIn('signingConfigs.getByName("debug")', gradle)
        self.assertIn('checkReleaseBuilds = true', gradle)

    def test_restricted_permissions(self):
        manifest = ET.parse(APP / "src/main/AndroidManifest.xml")
        names = {p.attrib['{http://schemas.android.com/apk/res/android}name']
                 for p in manifest.getroot() if p.tag.startswith('uses-permission')}
        self.assertFalse({p for p in names if p.endswith(('_SMS', '_MMS', '_WAP_PUSH',
                          '.PROCESS_OUTGOING_CALLS', '.QUERY_ALL_PACKAGES',
                          '.MANAGE_EXTERNAL_STORAGE', '.REQUEST_INSTALL_PACKAGES'))})

    def test_role_checks(self):
        main = (SRC / "ui/MainActivity.kt").read_text()
        start = main.index('val defaultDialerLauncher =')
        end = main.index('// Camera permission', start)
        block = main[start:end]
        self.assertIn('isDefaultDialer = DefaultDialerHelper.isDefaultDialer(context)', block)
        self.assertIn('if (missing.isNotEmpty() && DefaultDialerHelper.isDefaultDialer(context))', block)
        self.assertNotIn('_CALL_LOG', main[:start] + main[end:])
        repo = (SRC / 'data/UnifiedCallLogRepository.kt').read_text()
        self.assertIn('if (!DefaultDialerHelper.isDefaultDialer(appContext) ||', repo)
        self.assertIn('if (!DefaultDialerHelper.isDefaultDialer(appContext)) return@forEach', repo)
