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

    def test_role_loss_invalidates_and_serializes_call_history(self):
        main = (SRC / "ui/MainActivity.kt").read_text()
        repo = (SRC / "data/UnifiedCallLogRepository.kt").read_text()
        for signal in ("Lifecycle.Event.ON_RESUME", "registerDefaultDialerChangedReceiver(context)"):
            block = main.split(signal, 1)[1].split("\n            }", 1)[0]
            self.assertIn("app.callLogRepository.onRoleOrPermissionChanged()", block)
        self.assertIn("unregisterDefaultDialerChangedReceiver(context, dialerChangedReceiver)", main)
        invalidation = repo.split("fun onRoleOrPermissionChanged()", 1)[1].split("override fun", 1)[0]
        self.assertLess(invalidation.index("refreshGeneration.incrementAndGet()"),
                        invalidation.index("_callLogs.value ="))
        self.assertIn("CallTransportType.SIP", invalidation)
        publish = repo.split("withContext(Dispatchers.Main.immediate)", 1)[1].split("fun addSip", 1)[0]
        self.assertLess(publish.index("gen != refreshGeneration.get()"), publish.index("_callLogs.value ="))
        self.assertIn("_callLogs.value = history.visible(", publish)
        self.assertIn("callLogAccess = DefaultDialerHelper.hasCallLogAccess(appContext)", publish)
        self.assertIn("contactsAccess = ContextCompat.checkSelfPermission(", publish)
        self.assertIn("appContext, Manifest.permission.READ_CONTACTS", publish)
        self.assertIn("== PackageManager.PERMISSION_GRANTED", publish)
        selection = (SRC / "data/HistorySnapshot.kt").read_text()
        self.assertIn("callLogAccess && contactsAccess -> namedMerged", selection)
        self.assertIn("callLogAccess -> merged", selection)
        self.assertIn("contactsAccess -> namedSip", selection)
        self.assertIn("else -> sip", selection)

    def test_favorite_writes_cannot_cancel_history_permission_refresh(self):
        repo = (SRC / "data/UnifiedCallLogRepository.kt").read_text()
        for name in ("addFavorite", "updateFavorite", "removeFavorite"):
            body = repo.split(f"fun {name}(", 1)[1].split("\n    }", 1)[0]
            self.assertIn("refreshFavorites()", body)
            self.assertNotIn("refreshGeneration", body)
        reload = repo.split("suspend fun refreshFavorites()", 1)[1].split("\n    }", 1)[0]
        self.assertNotIn("refreshGeneration", reload)
        self.assertLess(reload.index("favoritesGeneration.incrementAndGet()"), reload.index("readFavorites()"))
        self.assertIn("if (generation == favoritesGeneration.get()) _favorites.value = rows", reload)
