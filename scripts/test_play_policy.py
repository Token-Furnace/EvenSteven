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


def expression_body(source, name):
    """The whole expression of the only `fun name(...): Boolean =`, without comments.

    It ends where the next declaration or a closing brace begins, not at a blank
    line: Kotlin continues an expression after blank and comment lines.
    """
    source = re.sub(r'/\*.*?\*/|//[^\n]*', '', source, flags=re.S)
    if len(re.findall(rf'\bfun {name}\b', source)) != 1:
        return None
    found = re.search(
        rf'\bfun {name}\([^)]*\): Boolean =(.*?)'
        r'(?=\n\s*(?:\}|@|(?:(?:internal|private|public|protected|override|suspend|inline|const|data)\s+)*'
        r'(?:fun|val|var|class|object|interface)\b)|\Z)', source, re.S)
    return ' '.join(found.group(1).split()) if found else None


def call_log_rule_is_exact(helper):
    """Call-log access needs the phone role and the permission, and nothing else opens it."""
    return (
        expression_body(helper, 'hasCallLogAccess') ==
        'callLogAccessAllowed( phoneRoleHeld = isDefaultDialer(context), '
        'readPermissionGranted = context.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == '
        'PackageManager.PERMISSION_GRANTED, )' and
        expression_body(helper, 'callLogAccessAllowed') == 'phoneRoleHeld && readPermissionGranted'
    )


def sms_access(source):
    """Patterns of SMS_ACCESS found in source, also after joining split strings."""
    joined = re.sub(r'\$\{\s*"([^"]*)"\s*\}', r'\1', source)
    joined = re.sub(r'"\s*\+\s*"', '', joined)
    return [p for p in SMS_ACCESS if re.search(p, source) or re.search(p, joined)]


ALLOWED_SMS_FILES = {
    "app/src/main/java/org/evensteven/phone/ui/messages/CarrierMessageSizeCapProof.kt",
}


def sms_access_hits(sources):
    """Find carrier SMS access outside the SMS package and explicit config reader."""
    hits = {}
    for rel, source in sorted(sources.items()):
        if rel in ALLOWED_SMS_FILES or rel.startswith("app/src/main/java/org/evensteven/phone/sms/"):
            continue
        found = sms_access(source)
        if found:
            hits[rel] = found
    return hits


class PlayPolicy(unittest.TestCase):
    def test_build(self):
        gradle = (APP / "build.gradle.kts").read_text()
        self.assertIn('applicationId = "org.evensteven.phone"', gradle)
        self.assertRegex(gradle, r'targetSdk\s*=\s*(?:3[6-9]|[4-9]\d)\b')
        self.assertNotIn('signingConfigs.getByName("debug")', gradle)
        self.assertIn('checkReleaseBuilds = true', gradle)
        # One base code of 15 or higher for everything (phones carry 122/127;
        # Play needs 150 or more): the split scheme is B*10+offset.
        base = re.search(r'versionCode\s*=\s*(\d+)', gradle)
        self.assertIsNotNone(base)
        self.assertGreaterEqual(int(base.group(1)), 15)

    def test_restricted_permissions(self):
        manifest = ET.parse(APP / "src/main/AndroidManifest.xml")
        names = {p.attrib['{http://schemas.android.com/apk/res/android}name']
                 for p in manifest.getroot() if p.tag.startswith('uses-permission')}
        # Carrier SIM texting is part of the normal app: the RoleManager-
        # eligible permission set is declared on purpose (issue #38/#39/#41
        # activation slice, merged). Anything else with an SMS/MMS/WAP_PUSH
        # suffix still fails, as do the always-forbidden declarations.
        role_eligible = {
            'android.permission.RECEIVE_SMS', 'android.permission.READ_SMS',
            'android.permission.SEND_SMS', 'android.permission.RECEIVE_MMS',
            'android.permission.RECEIVE_WAP_PUSH',
        }
        stray = {p for p in names if p.endswith(('_SMS', '_MMS', '_WAP_PUSH',
                          '.PROCESS_OUTGOING_CALLS', '.QUERY_ALL_PACKAGES',
                          '.MANAGE_EXTERNAL_STORAGE', '.REQUEST_INSTALL_PACKAGES'))}
        stray -= role_eligible
        self.assertFalse(stray)
        self.assertLessEqual(role_eligible, names)

    def test_sms_is_always_on(self):
        # Issue #38: carrier SMS is part of the normal app now (one main,
        # no flavor, no opt-in property). Release builds compile the carrier
        # stack, link the carrier modules ungated, and declare the role
        # surface; carrier provider access stays role-gated in code.
        gradle = (APP / "build.gradle.kts").read_text()
        self.assertNotIn('smsRoleProof', gradle)
        self.assertNotIn('smsProofShip', gradle)
        self.assertNotIn('smsRoleScope', gradle)
        for module in (":sms-inbound", ":sms-persistence", ":sms-provider"):
            dep = f'implementation(project("{module}"))'
            self.assertIn(dep, gradle)
            self.assertNotIn(f'add("smsRoleProofImplementation", project("{module}"))', gradle)
        # Main source set: carrier SMS access lives in the sms package (and
        # the one carrier-config cap reader); anywhere else it must move there.
        main_java = APP / "src/main/java"
        sources = {
            str(p.relative_to(ROOT)): p.read_text(errors="ignore")
            for p in sorted(main_java.rglob("*"))
            if p.suffix in (".kt", ".java")
        }
        hits = sms_access_hits(sources)
        self.assertEqual({}, hits, f"carrier SMS access outside the sms package: {hits}")
        # Release manifest declares the role-eligible delivery surface.
        manifest_text = (APP / "src/main/AndroidManifest.xml").read_text()
        for declared in ("SMS_DELIVER", "WAP_PUSH_DELIVER", "RESPOND_VIA_MESSAGE"):
            self.assertIn(declared, manifest_text)
        for guarded in ("BROADCAST_SMS", "BROADCAST_WAP_PUSH", "SEND_RESPOND_VIA_MESSAGE"):
            self.assertIn(guarded, manifest_text)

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

    def test_smsmanager_mutation_in_report_is_rejected(self):
        # Negative control: inserting a carrier API reference into the report
        # must be caught by the same outside-package scan used on the real tree.
        report = "app/src/main/java/org/evensteven/phone/report/MessageStateReport.kt"
        mutated = "package org.evensteven.phone.report\nclass MessageStateReport { val forbidden = SmsManager }"
        hits = sms_access_hits({report: mutated})
        self.assertIn(report, hits)
        self.assertIn(r'SmsManager', hits[report])

    def assert_dialer_request_guarded(self, main, decisions):
        callback = main.index('val defaultDialerLauncher =')
        result = main[callback:main.index('\n    }', callback)]
        call = result.index('SetupDecisions.requestAfterDialer(')
        self.assertIn('isDefaultDialer = DefaultDialerHelper.isDefaultDialer(context)', result[:call])
        args = result[call:result.index('\n        )', call)]
        self.assertIn('isDefaultDialer = isDefaultDialer,', args)
        self.assertIn('stillDefault = { DefaultDialerHelper.isDefaultDialer(context) },', args)
        self.assertIn('launch = { permissionsLauncher.launch(it) },', args)
        self.assertEqual(1, result.count('permissionsLauncher.launch('))

        start = decisions.index('fun requestAfterDialer(')
        body = decisions[start:decisions.index('\n    }', start)]
        self.assertIn('if (!isDefaultDialer) return', body)
        self.assertIn('MainPermissionDecisions.callLogPermissionsToRequestAfterDefaultDialer(', body)
        self.assertEqual(1, body.count('launch('))
        self.assertRegex(body, r'\n +if \(missing\.isNotEmpty\(\) && stillDefault\(\)\) launch\(missing\.toTypedArray\(\)\)\s*$')

    def test_dialer_guard_rejects_stale_role_or_unguarded_launch(self):
        main = (SRC / 'ui/MainActivity.kt').read_text()
        decisions = (SRC / 'ui/setup/SetupDecisions.kt').read_text()
        stale = main.replace('stillDefault = { DefaultDialerHelper.isDefaultDialer(context) }',
                             'stillDefault = { isDefaultDialer }')
        unchecked = decisions.replace(' && stillDefault()', '')
        for caller, helper in [(stale, decisions), (main, unchecked)]:
            with self.assertRaises(AssertionError):
                self.assert_dialer_request_guarded(caller, helper)


    def test_role_checks(self):
        main = (SRC / "ui/MainActivity.kt").read_text()
        start = main.index('val defaultDialerLauncher =')
        end = main.index('// Camera permission', start)
        decisions = (SRC / 'ui/setup/SetupDecisions.kt').read_text()
        self.assert_dialer_request_guarded(main, decisions)
        self.assertNotIn('_CALL_LOG', main[:start] + main[end:])
        repo = (SRC / 'data/UnifiedCallLogRepository.kt').read_text()
        # The call log is read only behind the one shared check, and that check
        # needs the phone role and the permission. Holding the role is the user's
        # choice (#1644); without it nothing is read, whatever the permission says.
        read = repo.split('private fun readSystemCellularLogs(', 1)[1]
        self.assertRegex(read, r'^[^\n]*\{\n\s*if \(!DefaultDialerHelper\.hasCallLogAccess\(appContext\)\) return emptyList\(\)')
        helper = (SRC / 'telecom/DefaultDialerHelper.kt').read_text()
        self.assertTrue(call_log_rule_is_exact(helper))
        self.assertIn('if (!DefaultDialerHelper.isDefaultDialer(appContext)) return@forEach', repo)

    def test_loosened_call_log_rule_is_rejected(self):
        helper = (SRC / 'telecom/DefaultDialerHelper.kt').read_text()
        rule = 'phoneRoleHeld && readPermissionGranted'
        wrapper_end = '            PackageManager.PERMISSION_GRANTED,\n    )\n'
        self.assertEqual(1, helper.count(rule))
        self.assertEqual(1, helper.count(wrapper_end))
        for loosened in ('phoneRoleHeld', 'readPermissionGranted', 'phoneRoleHeld || readPermissionGranted'):
            self.assertFalse(call_log_rule_is_exact(helper.replace(rule, loosened)), loosened)
        for gap in ('\n', '\n\n', '\n    // note\n', '\n\n    /* note\n\n */\n', ' '):
            for operator in ('||', '.or'):
                more = gap + f'        {operator} (readPermissionGranted)\n'
                self.assertFalse(call_log_rule_is_exact(helper.replace(rule, rule + more)), repr(more))
                more = gap + f'        {operator} (true)\n'
                self.assertFalse(
                    call_log_rule_is_exact(helper.replace(wrapper_end, wrapper_end.rstrip() + more)), repr(more))
        # A second function of the same name could be the one that is called.
        self.assertFalse(call_log_rule_is_exact(
            helper + '\ninternal fun callLogAccessAllowed(phoneRoleHeld: Boolean): Boolean = true\n'))
        # Comments alone change nothing.
        self.assertTrue(call_log_rule_is_exact(helper.replace(rule, rule + '\n    // note\n')))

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
        self.assertIn("private fun readLocalSipLogs(): Pair<List<UnifiedCallRecord>?, String?>", repo)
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
