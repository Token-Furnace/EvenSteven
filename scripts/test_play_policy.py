"""Source guardrails. Release review also requires merged artifacts and device tests."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app"
SRC = APP / "src/main/java/org/evensteven/phone"


# Carrier SMS access under any spelling (#744): the plain names, the platform's
# literal values for them, and reflective or assembled access to the same thing.
# If this fails, move the code to the smsRoleProof source set; do not respell it.
SMS_ACCESS = (
    r'ROLE_SMS', r'Telephony\.Sms', r'SmsManager',
    r'android\.app\.role\.SMS', r'provider\.Telephony', r'getDefaultSmsPackage',
    r'android\.provider\.(?:action|extra)\.\w*SMS', r'content://(?:sms|mms-sms)\b',
    # A class loaded by name must be one plain literal, so this check can read it.
    r'\b(?:forName|loadClass)\((?!\s*"(?:[^"$\\]|\\\$)+"\s*[,)])',
    # Role calls take the platform constant, never a string value.
    r'\b(?:isRoleHeld|isRoleAvailable|createRequestRoleIntent)\(\s*"',
)


def sms_access(source):
    """Patterns of SMS_ACCESS found in source, also after joining split strings."""
    joined = re.sub(r'\$\{\s*"([^"]*)"\s*\}', r'\1', source)
    joined = re.sub(r'"\s*\+\s*"', '', joined)
    return [p for p in SMS_ACCESS if re.search(p, source) or re.search(p, joined)]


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

    def test_sms_role_proof_is_opt_in_only(self):
        # Issue #38: carrier SMS exists only behind the opt-in smsRoleProof
        # Gradle property. Release builds must not compile the proof flavor,
        # link the carrier stack, prompt for the SMS role, or access the
        # carrier provider.
        gradle = (APP / "build.gradle.kts").read_text()
        self.assertRegex(
            gradle,
            r'val smsRoleProof = providers\.gradleProperty\("smsRoleProof"\)\.orNull == "true"')
        self.assertIn(
            'buildConfigField("boolean", "SMS_ROLE_PROOF", smsRoleProof.toString())', gradle)
        # Flavor dimension and carrier deps exist only inside the opt-in gate.
        self.assertRegex(
            gradle,
            r'if \(smsRoleProof\) \{\s*flavorDimensions \+= "smsRoleScope"')
        for module in (":sms-inbound", ":sms-persistence", ":sms-provider"):
            dep = f'add("smsRoleProofImplementation", project("{module}"))'
            self.assertIn(dep, gradle)
            self.assertIn("if (smsRoleProof)", gradle[:gradle.index(dep)])
        # Proof variants are debug-only unless the explicit non-Play ship
        # property is set (docs/SMS-NONPLAY-RELEASE.md): a build that
        # sets neither property cannot produce any SMS variant. Shipping requires the proof property (fail-fast).
        self.assertRegex(
            gradle,
            r'if \(smsRoleProof && !smsProofShip && variant\.buildType != "debug"\) \{\s*variant\.enable = false')
        self.assertIn('if (smsProofShip && !smsRoleProof)', gradle)
        self.assertIn(
            'val smsProofShip = providers.gradleProperty("smsProofShip").orNull == "true"',
            gradle)
        # Main source set: no SMS role request and no carrier provider access.
        main_java = APP / "src/main/java"
        hits = {str(p.relative_to(ROOT)): found
                for p in sorted(main_java.rglob("*")) if p.suffix in (".kt", ".java")
                if (found := sms_access(p.read_text(errors="ignore")))}
        self.assertEqual({}, hits, f"carrier SMS access in release sources: {hits}")
        # Release manifest declares no carrier SMS/MMS delivery components.
        manifest_text = (APP / "src/main/AndroidManifest.xml").read_text()
        self.assertNotIn("SMS_DELIVER", manifest_text)
        self.assertNotIn("WAP_PUSH_DELIVER", manifest_text)
        self.assertNotIn("RESPOND_VIA_MESSAGE", manifest_text)

    def test_play_bundle_is_explicit(self):
        # Owner decision 2026-12-23 (docs/PLAY-BUNDLE.md): the Play bundle has
        # SIM texting, but only with -PplayShip=true and both SMS properties.
        gradle = (APP / "build.gradle.kts").read_text()
        self.assertIn('val playShip = providers.gradleProperty("playShip").orNull == "true"', gradle)
        self.assertIn(
            'if (playShip && !(smsProofShip && moonshineEngine && linphoneTapNative && !enableAbiSplits))', gradle)

    def test_disguised_sms_access_is_caught(self):
        for disguised in (
                'rm.isRoleHeld("android.app.role.SMS")',
                'rm.isRoleHeld("android.app.role." + suffix)',
                'Class.forName("android.provider.Telephony." + "Sms")',
                'Class.forName("android.provider.Telephony\\$Sms")',
                'Class.forName(prefix + "Sms")',
                'Class.forName("android.telephony.${name}")',
                'loader.loadClass(name)',
                'val n = "android.telephony.Sms" +\n    "Manager"',
                'val n = "android.telephony.Sms${"Manager"}"',
                'import android.provider.Telephony as T',
                'cls.getMethod("getDefaultSmsPackage", Context::class.java)',
                'Uri.parse("content://sms/raw")',
                'IntentFilter("android.provider.action.DEFAULT_SMS_PACKAGE_CHANGED")'):
            self.assertTrue(sms_access(disguised), disguised)
        for legitimate in (
                'Class.forName("android.telecom.ImsReasonInfo")',
                'Class.forName("com.nothing.ketchum.GlyphFrame\\$Builder")',
                'cause.javaClass.getMethod("getCode").invoke(cause)',
                'rm.isRoleHeld(RoleManager.ROLE_DIALER)',
                'SubscriptionManager.getDefaultSmsSubscriptionId()'):
            self.assertEqual([], sms_access(legitimate), legitimate)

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
        self.assertIn("_callLogs.value = HistoryPublication.visible(", publish)
        self.assertIn("previous = _callLogs.value", publish)
        self.assertIn("sipLogs = labeledSip", publish)
        # Refreshes are serialized and a failed local SIP read is never
        # published as an authoritative empty history (#34 step 4).
        self.assertIn("refreshMutex.withLock", repo)
        self.assertIn("private fun readLocalSipLogs(): List<UnifiedCallRecord>?", repo)
        self.assertIn("if (sipLogs == null) {", (ROOT / "data/src/main/kotlin/org/evensteven/phone/data/HistorySnapshot.kt").read_text())
        self.assertIn("callLogAccess = DefaultDialerHelper.hasCallLogAccess(appContext)", publish)
        self.assertIn("contactsAccess = ContextCompat.checkSelfPermission(", publish)
        self.assertIn("appContext, Manifest.permission.READ_CONTACTS", publish)
        self.assertIn("== PackageManager.PERMISSION_GRANTED", publish)
        selection = (ROOT / "data/src/main/kotlin/org/evensteven/phone/data/HistorySnapshot.kt").read_text()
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
