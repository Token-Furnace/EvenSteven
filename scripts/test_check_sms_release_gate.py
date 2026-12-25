import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from check_sms_release_gate import check, main


def write_tree(root: Path, *, build: str, manifest: str) -> None:
    (root / "app/src/main").mkdir(parents=True, exist_ok=True)
    (root / "app/build.gradle.kts").write_text(build, encoding="utf-8")
    (root / "app/src/main/AndroidManifest.xml").write_text(manifest, encoding="utf-8")


CLEAN_BUILD = """\
plugins {
    id("com.android.application")
}

android {
    defaultConfig {
        versionCode = 15
    }
}

dependencies {
    implementation(project(":core-model"))
    implementation(project(":sms-inbound"))
    implementation(project(":sms-persistence"))
    implementation(project(":sms-provider"))
}
"""

CLEAN_MANIFEST = """\
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="org.evensteven.phone">
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.RECEIVE_SMS" />
    <uses-permission android:name="android.permission.READ_SMS" />
    <uses-permission android:name="android.permission.SEND_SMS" />
    <uses-permission android:name="android.permission.RECEIVE_MMS" />
    <uses-permission android:name="android.permission.RECEIVE_WAP_PUSH" />
    <application android:label="@string/app_name">
        <receiver
            android:name="org.evensteven.phone.sms.eligibility.SmsDeliveryEligibilityReceiver"
            android:enabled="true"
            android:exported="true"
            android:permission="android.permission.BROADCAST_SMS">
            <intent-filter>
                <action android:name="android.provider.Telephony.SMS_DELIVER" />
            </intent-filter>
        </receiver>
        <receiver
            android:name="org.evensteven.phone.sms.eligibility.MmsDeliveryEligibilityReceiver"
            android:enabled="true"
            android:exported="true"
            android:permission="android.permission.BROADCAST_WAP_PUSH">
            <intent-filter>
                <action android:name="android.provider.Telephony.WAP_PUSH_DELIVER" />
                <data android:mimeType="application/vnd.wap.mms-message" />
            </intent-filter>
        </receiver>
        <activity
            android:name="org.evensteven.phone.sms.eligibility.ComposeEligibilityActivity"
            android:enabled="true"
            android:exported="true"
            android:excludeFromRecents="true">
            <intent-filter>
                <action android:name="android.intent.action.SENDTO" />
                <action android:name="android.intent.action.VIEW" />
                <category android:name="android.intent.category.DEFAULT" />
                <category android:name="android.intent.category.BROWSABLE" />
                <data android:scheme="sms" />
                <data android:scheme="smsto" />
                <data android:scheme="mms" />
                <data android:scheme="mmsto" />
            </intent-filter>
        </activity>
        <service
            android:name="org.evensteven.phone.sms.eligibility.RespondEligibilityService"
            android:enabled="true"
            android:exported="true"
            android:permission="android.permission.SEND_RESPOND_VIA_MESSAGE">
            <intent-filter>
                <action android:name="android.intent.action.RESPOND_VIA_MESSAGE" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:scheme="sms" />
                <data android:scheme="smsto" />
            </intent-filter>
        </service>
    </application>
</manifest>
"""


class SmsReleaseGate(unittest.TestCase):
    def test_clean_tree_passes(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            write_tree(root, build=CLEAN_BUILD, manifest=CLEAN_MANIFEST)
            self.assertEqual(check(root), [])

    def test_flavor_token_leftover_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            build = CLEAN_BUILD.replace(
                'implementation(project(":sms-inbound"))',
                'if (smsRoleProof) { add("smsRoleProofImplementation", project(":sms-inbound")) }',
            )
            write_tree(root, build=build, manifest=CLEAN_MANIFEST)
            findings = check(root)
            self.assertTrue(any("sms-flavor-leftover" in f for f in findings), findings)

    def test_manifest_sms_permission_missing_fails(self):
        for perm in ("RECEIVE_SMS", "READ_SMS", "SEND_SMS", "RECEIVE_MMS", "RECEIVE_WAP_PUSH"):
            with self.subTest(perm=perm):
                with tempfile.TemporaryDirectory() as td:
                    root = Path(td)
                    manifest = CLEAN_MANIFEST.replace(
                        f'<uses-permission android:name="android.permission.{perm}" />\n',
                        "",
                    )
                    write_tree(root, build=CLEAN_BUILD, manifest=manifest)
                    findings = check(root)
                    self.assertTrue(
                        any("sms-manifest-permission" in f and perm in f for f in findings),
                        findings,
                    )

    def test_unbound_permission_string_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            manifest = CLEAN_MANIFEST.replace(
                '<receiver\n            android:name="org.evensteven.phone.sms.eligibility.SmsDeliveryEligibilityReceiver"',
                '<receiver\n            android:name="org.evensteven.phone.sms.eligibility.SmsDeliveryEligibilityReceiver" android:permission="android.permission.RECEIVE_SMS"',
            )
            write_tree(root, build=CLEAN_BUILD, manifest=manifest)
            findings = check(root)
            self.assertTrue(any("sms-permission-unbound" in f for f in findings), findings)

    def test_commented_entry_point_block_fails(self):
        import re as _re
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            m = _re.search(
                r'<receiver\s+android:name="org\.evensteven\.phone\.sms\.eligibility\.SmsDeliveryEligibilityReceiver".*?</receiver>',
                CLEAN_MANIFEST, _re.S,
            )
            block = m.group(0)
            manifest = CLEAN_MANIFEST.replace(block, "<!--" + block + "-->")
            write_tree(root, build=CLEAN_BUILD, manifest=manifest)
            findings = check(root)
            self.assertTrue(any("sms-entry-point" in f for f in findings), findings)
            self.assertTrue(any("sms-comment-leftover" in f or "SMS delivery receiver missing" in f for f in findings), findings)

    def test_sender_guard_removed_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            manifest = CLEAN_MANIFEST.replace(
                'android:permission="android.permission.BROADCAST_SMS"',
                'android:exported="true"',
            )
            write_tree(root, build=CLEAN_BUILD, manifest=manifest)
            findings = check(root)
            self.assertTrue(any("sms-entry-point" in f for f in findings), findings)

    def test_respond_service_guard_removed_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            manifest = CLEAN_MANIFEST.replace(
                'android:permission="android.permission.SEND_RESPOND_VIA_MESSAGE"',
                'android:exported="false"',
            )
            write_tree(root, build=CLEAN_BUILD, manifest=manifest)
            findings = check(root)
            self.assertTrue(any("sms-entry-point" in f for f in findings), findings)

    def test_smsroleproof_component_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            manifest = CLEAN_MANIFEST.replace(
                "org.evensteven.phone.sms.eligibility.SmsDeliveryEligibilityReceiver",
                "org.evensteven.phone.smsRoleProof.SmsDeliveryEligibilityReceiver",
            )
            write_tree(root, build=CLEAN_BUILD, manifest=manifest)
            findings = check(root)
            self.assertTrue(any("sms-manifest-component" in f for f in findings), findings)

    def test_gated_carrier_module_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            build = CLEAN_BUILD.replace(
                'implementation(project(":sms-inbound"))',
                'if (engineFree) { implementation(project(":sms-inbound")) }',
            )
            write_tree(root, build=build, manifest=CLEAN_MANIFEST)
            findings = check(root)
            self.assertTrue(any("sms-carrier" in f for f in findings), findings)

    def test_comment_mentions_do_not_fail(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            build = CLEAN_BUILD.replace(
                'implementation(project(":sms-inbound"))',
                'implementation(project(":sms-inbound"))\n'
                '// NOTE: the old smsRoleProof flavor used smsRoleScope and .smsroleproof\n'
                '// suffixes; the split is gone, keep the modules ungated.',
            )
            manifest = CLEAN_MANIFEST.replace(
                "    </application>",
                "        <!-- smsRoleProof SmsRoleProofReceiver SEND_SMS would be bad but this is a comment -->\n"
                "    </application>",
            )
            write_tree(root, build=build, manifest=manifest)
            self.assertEqual(check(root), [])

    def test_main_exit_codes(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            write_tree(root, build=CLEAN_BUILD, manifest=CLEAN_MANIFEST)
            self.assertEqual(main(["--root", str(root)]), 0)

            bad = CLEAN_MANIFEST.replace(
                '<uses-permission android:name="android.permission.RECEIVE_SMS" />\n',
                "",
            )
            write_tree(root, build=CLEAN_BUILD, manifest=bad)
            self.assertEqual(main(["--root", str(root)]), 1)

        self.assertEqual(main(["--root", "/no/such/path/for-sms-gate-test"]), 2)

    def test_current_tree_is_clean(self):
        """The checker must pass on the real tree (acceptance criterion)."""
        here = Path(__file__).resolve()
        files_root = here.parents[1]
        if (files_root / "app/build.gradle.kts").is_file():
            findings = check(files_root)
            self.assertEqual(findings, [], "current tree should be clean")


if __name__ == "__main__":
    unittest.main()
