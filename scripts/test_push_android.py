"""Tests for check_push_android.py (#19 slice 2).

Hermetic: tempfile copies of the real settings, Gradle files, manifests and
sources are mutated only inside the copy; the real tree is also checked
read-only. The merged-manifest assertions run against a synthetic merged
manifest that mirrors what AGP emits (fully qualified names, the
smsRoleProof flavor's exported SMS receiver, the removed Firebase service).
"""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
CHK = HERE / "check_push_android.py"
sys.path.insert(0, str(HERE))
import check_push_android as guard  # noqa: E402

LIB_MANIFEST = "feature-push-android/src/main/AndroidManifest.xml"
LIB_BUILD = "feature-push-android/build.gradle.kts"
APP_MANIFEST = "app/src/main/AndroidManifest.xml"

MERGED_TEMPLATE = """\
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools"
    package="org.evensteven.phone">
    <queries>
        <package android:name="com.tailscale.ipn" />
        <intent>
            <action android:name="org.unifiedpush.android.distributor.REGISTER" />
        </intent>
    </queries>
    <application>
        <receiver
            android:name="org.evensteven.phone.push.UnifiedPushReceiver"
            android:enabled="true"
            android:exported="true">
            <intent-filter>
                <action android:name="org.unifiedpush.android.connector.MESSAGE" />
                <action android:name="org.unifiedpush.android.connector.UNREGISTERED" />
                <action android:name="org.unifiedpush.android.connector.NEW_ENDPOINT" />
                <action android:name="org.unifiedpush.android.connector.REGISTRATION_FAILED" />
            </intent-filter>
        </receiver>
        <service
            android:name="org.evensteven.phone.push.RaiseToForegroundService"
            android:enabled="true"
            android:exported="true">
            <intent-filter>
                <action android:name="org.unifiedpush.android.connector.RAISE_TO_FOREGROUND" />
            </intent-filter>
        </service>
        <receiver
            android:name="org.evensteven.phone.sms.eligibility.SmsDeliveryEligibilityReceiver"
            android:enabled="true"
            android:exported="true"
            android:permission="android.permission.BROADCAST_SMS">
            <intent-filter>
                <action android:name="android.provider.Telephony.SMS_DELIVER" />
            </intent-filter>
        </receiver>
    </application>
</manifest>
"""


def copy_tree(dest):
    dest = Path(dest)
    for rel in ("settings.gradle.kts", "app/build.gradle.kts", APP_MANIFEST):
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / rel, target)
    shutil.copytree(
        ROOT / "feature-push-android", dest / "feature-push-android",
        ignore=shutil.ignore_patterns("build"),
    )
    shutil.copytree(
        ROOT / "app/src/main/java/org/evensteven/phone/push",
        dest / "app/src/main/java/org/evensteven/phone/push",
    )
    return dest


class PushAndroidBoundary(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = copy_tree(self._tmp.name)

    # -- helpers -------------------------------------------------------

    def assert_problem(self, needle):
        found = guard.problems(self.root)
        self.assertTrue(found, "mutation must fail the checker")
        self.assertTrue(any(needle in p for p in found), found)

    def edit(self, rel, old, new, count=1):
        p = self.root / rel
        text = p.read_text()
        self.assertIn(old, text)
        p.write_text(text.replace(old, new, count))

    def append(self, rel, text):
        p = self.root / rel
        p.write_text(p.read_text() + text)

    def write_merged(self, text=MERGED_TEMPLATE):
        path = self.root / "merged/AndroidManifest.xml"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)
        return path

    # -- real and copied trees ----------------------------------------

    def test_real_tree_is_green(self):
        self.assertEqual(guard.problems(ROOT), [])

    def test_copied_tree_is_green(self):
        self.assertEqual(guard.problems(self.root), [])

    def test_cli_exit_zero_on_real_tree(self):
        r = subprocess.run(
            [sys.executable, "-B", str(CHK), str(ROOT)],
            capture_output=True, text=True,
        )
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("0 violation(s)", r.stdout)

    # -- source manifest ----------------------------------------------

    def test_receiver_not_exported_fails(self):
        self.edit(
            LIB_MANIFEST,
            'android:name="org.evensteven.phone.push.UnifiedPushReceiver"\n'
            '            android:enabled="true"\n'
            '            android:exported="true"',
            'android:name="org.evensteven.phone.push.UnifiedPushReceiver"\n'
            '            android:enabled="true"\n'
            '            android:exported="false"',
        )
        self.assert_problem("must be exported=true")

    def test_extra_receiver_action_fails(self):
        self.edit(
            LIB_MANIFEST,
            '<action android:name="org.unifiedpush.android.connector.REGISTRATION_FAILED" />',
            '<action android:name="org.unifiedpush.android.connector.REGISTRATION_FAILED" />\n'
            '                <action android:name="org.unifiedpush.android.connector.UNKNOWN" />',
        )
        self.assert_problem("action set")

    def test_service_foreground_type_fails(self):
        self.edit(
            LIB_MANIFEST,
            'android:name="org.evensteven.phone.push.RaiseToForegroundService"',
            'android:name="org.evensteven.phone.push.RaiseToForegroundService"\n'
            '            android:foregroundServiceType="dataSync"',
        )
        self.assert_problem("foregroundServiceType")

    def test_permission_in_library_manifest_fails(self):
        self.edit(
            LIB_MANIFEST,
            "<application>",
            '<uses-permission android:name="android.permission.INTERNET" />\n'
            "    <application>",
        )
        self.assert_problem("no permissions")

    def test_extra_query_intent_fails(self):
        self.edit(
            LIB_MANIFEST,
            "</queries>",
            '    <intent>\n'
            '            <action android:name="org.unifiedpush.android.distributor.UNREGISTER" />\n'
            "        </intent>\n"
            "    </queries>",
        )
        self.assert_problem("<queries>")

    # -- build shape and deps -----------------------------------------

    def test_extra_project_dependency_fails(self):
        self.append(
            LIB_BUILD,
            '\ndependencies {\n    implementation(project(":app"))\n}\n',
        )
        self.assert_problem("project dependencies")

    def test_data_project_dependency_fails(self):
        self.append(
            LIB_BUILD,
            '\ndependencies {\n    implementation(project(":data"))\n}\n',
        )
        self.assert_problem("project dependencies")

    def test_path_kwarg_project_dependency_fails(self):
        self.append(
            LIB_BUILD,
            '\ndependencies {\n    implementation(project(path = ":data"))\n}\n',
        )
        self.assert_problem("project dependencies")

    def test_extra_arg_project_dependency_fails(self):
        # Checker finding on #726: project("...", configuration = ...) form
        # must not slip past the dependency-set extraction.
        self.append(
            LIB_BUILD,
            '\ndependencies {\n    implementation(project(":data", configuration = "default"))\n}\n',
        )
        self.assert_problem("project dependencies")

    def test_test_project_dependency_fails(self):
        self.append(
            LIB_BUILD,
            '\ndependencies {\n    testImplementation(project(":data"))\n}\n',
        )
        self.assert_problem("project dependencies")

    def test_junit_test_dependency_allowed(self):
        # The copied tree carries testImplementation(libs.junit) from the
        # real build file; test-scoped junit alone is not a violation.
        text = (self.root / LIB_BUILD).read_text()
        self.assertIn("testImplementation(libs.junit)", text)
        self.assertEqual(guard.problems(self.root), [])

    def test_other_test_dependency_still_fails(self):
        self.edit(
            LIB_BUILD,
            "testImplementation(libs.junit)",
            'testImplementation("org.junit.jupiter:junit-jupiter:5.10.0")',
        )
        self.assert_problem("unexpected test dependency")

    def test_androidtest_dependency_still_fails(self):
        self.edit(
            LIB_BUILD,
            "testImplementation(libs.junit)",
            "androidTestImplementation(libs.junit)",
        )
        self.assert_problem("unexpected test dependency")

    def test_application_plugin_fails(self):
        p = self.root / LIB_BUILD
        p.write_text(
            p.read_text().replace(
                "alias(libs.plugins.android.library)",
                "alias(libs.plugins.android.application)",
            )
        )
        self.assert_problem("missing 'alias(libs.plugins.android.library)'")

    def test_compose_token_fails(self):
        self.append(LIB_BUILD, "\n// compose\n")
        self.assert_problem("forbidden build token")

    # -- wiring and ownership -----------------------------------------

    def test_missing_app_dependency_fails(self):
        self.edit(
            "app/build.gradle.kts",
            'implementation(project(":feature-push-android"))\n',
            "",
        )
        self.assert_problem("app/build.gradle.kts")

    def test_missing_settings_include_fails(self):
        self.edit(
            "settings.gradle.kts",
            'include(":feature-push-android")\n',
            "",
        )
        self.assert_problem("settings.gradle.kts")

    def test_include_outside_shellonly_guard_fails(self):
        # ccpump defect on #562: include after the guard block must fail.
        self.edit(
            "settings.gradle.kts",
            'include(":feature-push-android")\n',
            "",
        )
        self.append(
            "settings.gradle.kts",
            '\ninclude(":feature-push-android")\n',
        )
        self.assert_problem("inside the !shellOnly guard")

    def test_inverted_shellonly_guard_fails(self):
        self.edit(
            "settings.gradle.kts",
            'if (!providers.gradleProperty("shellOnly").isPresent) {',
            'if (providers.gradleProperty("shellOnly").isPresent) {',
        )
        self.assert_problem("inside the !shellOnly guard")

    def test_app_layer_import_in_module_fails(self):
        self.append(
            "feature-push-android/src/main/java/org/evensteven/phone/push/PushNotificationManager.kt",
            "\nimport org.evensteven.phone.data.SettingsRepository\n",
        )
        self.assert_problem("forbidden app-layer import")

    def test_evensteven_app_import_in_module_fails(self):
        self.append(
            "feature-push-android/src/main/java/org/evensteven/phone/push/PushNotificationManager.kt",
            "\nimport org.evensteven.phone.EvenStevenApp\n",
        )
        self.assert_problem("forbidden app-layer import")

    def test_contract_import_in_module_is_allowed(self):
        self.append(
            "feature-push-android/src/main/java/org/evensteven/phone/push/PushNotificationManager.kt",
            "\nimport org.evensteven.phone.push.PushSettingsProvider\n"
            "import org.evensteven.phone.model.SipAccount\n",
        )
        self.assertEqual(guard.problems(self.root), [])

    # -- #19 slice 4 exported-component confinement ---------------------

    def test_component_without_exported_fails(self):
        self.edit(
            LIB_MANIFEST,
            "    <application>",
            '    <activity android:name="org.evensteven.phone.push.BogusActivity" />\n'
            "    <application>",
        )
        self.assert_problem("without explicit android:exported")

    def test_exported_component_outside_allowlist_fails(self):
        self.edit(
            LIB_MANIFEST,
            "    <application>",
            '    <receiver android:name="org.evensteven.phone.push.BogusReceiver" '
            'android:exported="true" />\n'
            "    <application>",
        )
        self.assert_problem("outside the push allowlist")

    def test_exported_google_service_in_allowlist(self):
        # The Google module's own FCM service is the only other push-owned
        # component allowed to be exported; it stays green as exported=false.
        google = self.root / "feature-push-google/src/main/AndroidManifest.xml"
        google.parent.mkdir(parents=True, exist_ok=True)
        google.write_text(
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android">'
            "<application>"
            '<service android:name="org.evensteven.phone.googlepush.'
            'EvenStevenFirebaseMessagingService" android:exported="true" />'
            "</application></manifest>"
        )
        found = guard.problems(self.root)
        self.assertFalse(any("outside the push allowlist" in p for p in found), found)

    def test_exported_component_outside_allowlist_google_fails(self):
        google = self.root / "feature-push-google/src/main/AndroidManifest.xml"
        google.parent.mkdir(parents=True, exist_ok=True)
        google.write_text(
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android">'
            "<application>"
            '<service android:name="org.evensteven.phone.googlepush.BogusService" '
            'android:exported="true" />'
            "</application></manifest>"
        )
        self.assert_problem("outside the push allowlist")

    # -- #19 slice 4 app push package anti-resurrection ------------------

    def test_resurrected_sneaky_push_file_in_app_fails(self):
        (
            self.root / "app/src/main/java/org/evensteven/phone/push/SneakyPush.kt"
        ).write_text("package org.evensteven.phone.push\n")
        self.assert_problem("resurrected push file outside allowlist")

    def test_push_adapters_allowlisted(self):
        self.assertEqual(
            sorted(p.name for p in
                   (self.root / "app/src/main/java/org/evensteven/phone/push").glob("*")),
            ["PushAppAdapters.kt"],
        )

    # -- #19 slice 4 app core-path import boundary -----------------------

    def test_core_path_import_of_implementation_push_type_fails(self):
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "SneakyCore.kt").write_text(
            "package org.evensteven.phone.service\n"
            "import org.evensteven.phone.push.PushNotificationManager\n"
        )
        self.assert_problem("core path imports implementation push type")

    def test_core_path_inline_fq_reference_fails(self):
        # Checker finding on #726: fully-qualified use without an import
        # line must not bypass the boundary.
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "SneakyInline.kt").write_text(
            "package org.evensteven.phone.service\n"
            "val m = org.evensteven.phone.push.PushNotificationManager\n"
        )
        self.assert_problem("core path references implementation push type")

    def test_core_path_split_fq_reference_fails(self):
        # Check finding on #19 adoption: the fully-qualified reference split
        # across lines evades the per-line scan.
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "SneakySplitFq.kt").write_text(
            "package org.evensteven.phone.service\n"
            "val m = org.evensteven.phone.push.\n"
            "    PushNotificationManager::class.java\n"
        )
        self.assert_problem("core path references implementation push type")

    def test_resurrected_push_file_in_kotlin_root_fails(self):
        # ccpump defect on #726: kotlin/ source roots compile too.
        sneaky = (self.root / "app/src/main/kotlin/org/evensteven/phone/push"
                  / "SneakyPush.kt")
        sneaky.parent.mkdir(parents=True, exist_ok=True)
        sneaky.write_text("package org.evensteven.phone.push\n")
        self.assert_problem("resurrected push file outside allowlist")

    def test_core_path_import_in_kotlin_root_fails(self):
        core = (self.root / "app/src/main/kotlin/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "SneakyCore.kt").write_text(
            "package org.evensteven.phone.service\n"
            "import org.evensteven.phone.push.PushNotificationManager\n"
        )
        self.assert_problem("core path imports implementation push type")

    def test_property_access_in_kotlin_root_fails(self):
        # Review ruling 2 on #739: kotlin/ source roots compile too, so the
        # member-access rule must scan them like the import boundary does.
        core = (self.root / "app/src/main/kotlin/org/evensteven/phone/ui")
        core.mkdir(parents=True, exist_ok=True)
        (core / "SneakyKotlinRootAccess.kt").write_text(
            "package org.evensteven.phone.ui\n"
            "fun f() { app.pushNotificationManager.stop() }\n"
        )
        self.assert_problem("pushNotificationManager member access")

    def test_core_path_fqn_in_string_literal_allowed(self):
        # ccpump defect on #726: string contents must not false-positive.
        core = (self.root / "app/src/main/java/org/evensteven/phone/data")
        core.mkdir(parents=True, exist_ok=True)
        (core / "Logging.kt").write_text(
            "package org.evensteven.phone.data\n"
            'val msg = "org.evensteven.phone.push.PushNotificationManager failed"\n'
        )
        found = guard.problems(self.root)
        self.assertFalse(
            any("core path references implementation push type" in p
                for p in found), found)

    def test_core_path_split_fqn_in_raw_string_allowed(self):
        # Review ruling 3 on #739: the split-line pass must run on the same
        # string-masked text as the inline scan, so a multi-line raw string
        # never false-positives.
        core = (self.root / "app/src/main/java/org/evensteven/phone/data")
        core.mkdir(parents=True, exist_ok=True)
        (core / "LoggingRaw.kt").write_text(
            "package org.evensteven.phone.data\n"
            'val msg = """org.evensteven.phone.push.\n'
            'PushNotificationManager failed"""\n'
        )
        found = guard.problems(self.root)
        self.assertFalse(
            any("core path references implementation push type" in p
                for p in found), found)

    def test_core_path_fqn_in_block_comment_allowed(self):
        # ccpump gap on #739: /* */ block comments must be masked by
        # _mask_kts_strings_comments too, so a commented FQN never trips the
        # inline scan.
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "BlockComment.kt").write_text(
            "package org.evensteven.phone.service\n"
            "/* org.evensteven.phone.push.PushNotificationManager */\n"
            "val ok = 1\n"
        )
        found = guard.problems(self.root)
        self.assertFalse(
            any("core path references implementation push type" in p
                for p in found), found)

    def test_core_path_fqn_after_char_literal_quote_fails(self):
        # ccpump defect on #739: a Kotlin char literal '"' used to flip the
        # masker into string state and blank the rest of the file, hiding a
        # fully-qualified reference behind it.
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "CharDesync.kt").write_text(
            "package org.evensteven.phone.service\n"
            "val c = '\"'\n"
            "val m = org.evensteven.phone.push.PushNotificationManager::class.java\n"
        )
        self.assert_problem("core path references implementation push type")

    def test_core_path_wildcard_push_import_fails(self):
        core = (self.root / "app/src/main/java/org/evensteven/phone/data")
        core.mkdir(parents=True, exist_ok=True)
        (core / "SneakyData.kt").write_text(
            "package org.evensteven.phone.data\n"
            "import org.evensteven.phone.push.*\n"
        )
        self.assert_problem("core path imports implementation push")

    def test_core_path_contract_import_allowed(self):
        core = (self.root / "app/src/main/java/org/evensteven/phone/network")
        core.mkdir(parents=True, exist_ok=True)
        (core / "OkNetwork.kt").write_text(
            "package org.evensteven.phone.network\n"
            "import org.evensteven.phone.push.PushMode\n"
            "import org.evensteven.phone.push.PushConfigHelper\n"
        )
        found = guard.problems(self.root)
        self.assertFalse(
            any("core path imports implementation push type" in p for p in found), found)

    def test_composition_root_manager_reference_allowed(self):
        # EvenStevenApp (composition root) keeps its legitimate manager-type
        # reference; the rule scans core-path packages only.
        root_pkg = self.root / "app/src/main/java/org/evensteven/phone"
        root_pkg.mkdir(parents=True, exist_ok=True)
        (root_pkg / "CompositionRoot.kt").write_text(
            "package org.evensteven.phone\n"
            "import org.evensteven.phone.push.PushNotificationManager\n"
        )
        found = guard.problems(self.root)
        self.assertFalse(
            any("core path imports implementation push type" in p for p in found), found)

    # -- #19 adoption: ui/ in the core-path scope -----------------------

    def test_ui_path_import_of_implementation_push_type_fails(self):
        ui = (self.root / "app/src/main/java/org/evensteven/phone/ui")
        ui.mkdir(parents=True, exist_ok=True)
        (ui / "SneakyUi.kt").write_text(
            "package org.evensteven.phone.ui\n"
            "import org.evensteven.phone.push.UnifiedPushProtocol\n"
        )
        self.assert_problem("core path imports implementation push type")

    def test_ui_path_inline_fq_reference_fails(self):
        ui = (self.root / "app/src/main/java/org/evensteven/phone/ui")
        ui.mkdir(parents=True, exist_ok=True)
        (ui / "SneakyUiInline.kt").write_text(
            "package org.evensteven.phone.ui\n"
            "val u = org.evensteven.phone.push.RaiseToForegroundService::class.java\n"
        )
        self.assert_problem("core path references implementation push type")

    def test_ui_path_wildcard_push_import_fails(self):
        ui = (self.root / "app/src/main/java/org/evensteven/phone/ui/settings")
        ui.mkdir(parents=True, exist_ok=True)
        (ui / "SneakyWildcard.kt").write_text(
            "package org.evensteven.phone.ui.settings\n"
            "import org.evensteven.phone.push.*\n"
        )
        self.assert_problem("core path imports implementation push wildcard")

    def test_core_path_import_non_last_line_fails(self):
        # Review ruling 1 on #739: the import-boundary match must stay inside
        # the per-line loop; an import followed by code (not the last line)
        # used to pass silently.
        ui = (self.root / "app/src/main/java/org/evensteven/phone/ui")
        ui.mkdir(parents=True, exist_ok=True)
        (ui / "SneakyUiMid.kt").write_text(
            "package org.evensteven.phone.ui\n"
            "import org.evensteven.phone.push.UnifiedPushProtocol\n"
            "fun f() = Unit\n"
        )
        self.assert_problem("core path imports implementation push type")

    def test_core_path_import_last_line_reported_once(self):
        ui = (self.root / "app/src/main/java/org/evensteven/phone/ui")
        ui.mkdir(parents=True, exist_ok=True)
        (ui / "SneakyUiLast.kt").write_text(
            "package org.evensteven.phone.ui\n"
            "fun f() = Unit\n"
            "import org.evensteven.phone.push.UnifiedPushProtocol\n"
        )
        found = guard.problems(self.root)
        hits = [p for p in found if "SneakyUiLast.kt" in p
                and "core path imports implementation push type" in p]
        self.assertEqual(len(hits), 1, found)

    def test_empty_core_path_file_passes(self):
        # Review ruling 1 on #739: an empty core-path file used to crash the
        # checker (UnboundLocalError on the stale loop variable).
        for rel in (
            "app/src/main/java/org/evensteven/phone/service/Empty.kt",
            "app/src/main/kotlin/org/evensteven/phone/service/Empty.kt",
            "app/src/main/java/org/evensteven/phone/ui/Empty.java",
        ):
            path = self.root / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("")
        self.assertEqual(guard.problems(self.root), [])

    def test_core_path_wildcard_last_line_reported_once(self):
        ui = (self.root / "app/src/main/java/org/evensteven/phone/data")
        ui.mkdir(parents=True, exist_ok=True)
        (ui / "SneakyWildLast.kt").write_text(
            "package org.evensteven.phone.data\n"
            "val x = 1\n"
            "import org.evensteven.phone.push.*\n"
        )
        found = guard.problems(self.root)
        hits = [p for p in found if "SneakyWildLast.kt" in p
                and "core path imports implementation push wildcard" in p]
        self.assertEqual(len(hits), 1, found)

    def test_ui_contract_import_allowed(self):
        # Settings UI legitimately uses the :feature-push contracts
        # (PushMode/PushConfigHelper); adding ui/ to the scanned packages
        # must not break them.
        ui = (self.root / "app/src/main/java/org/evensteven/phone/ui")
        ui.mkdir(parents=True, exist_ok=True)
        (ui / "OkSettingsUi.kt").write_text(
            "package org.evensteven.phone.ui\n"
            "import org.evensteven.phone.push.PushMode\n"
            "import org.evensteven.phone.push.PushConfigHelper\n"
            "import org.evensteven.phone.push.PushWakeChoice\n"
        )
        found = guard.problems(self.root)
        self.assertFalse(
            any("core path imports implementation push type" in p for p in found), found)

    # -- #19 adoption: pushNotificationManager member-access rule --------

    def test_property_access_in_service_fails(self):
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "SneakyService.kt").write_text(
            "package org.evensteven.phone.service\n"
            "fun f() { EvenStevenApp.instance.pushNotificationManager.startOrUpdate() }\n"
        )
        self.assert_problem("pushNotificationManager member access")

    def test_property_access_in_ui_fails(self):
        ui = (self.root / "app/src/main/java/org/evensteven/phone/ui")
        ui.mkdir(parents=True, exist_ok=True)
        (ui / "SneakyUiAccess.kt").write_text(
            "package org.evensteven.phone.ui\n"
            "fun f() { app.pushNotificationManager.handleIncomingPushWake() }\n"
        )
        self.assert_problem("pushNotificationManager member access")

    def test_property_access_in_data_fails(self):
        core = (self.root / "app/src/main/java/org/evensteven/phone/data")
        core.mkdir(parents=True, exist_ok=True)
        (core / "SneakyDataAccess.kt").write_text(
            "package org.evensteven.phone.data\n"
            "val x = manager.pushNotificationManager.state\n"
        )
        self.assert_problem("pushNotificationManager member access")

    def test_property_access_composition_root_allowed(self):
        root_pkg = self.root / "app/src/main/java/org/evensteven/phone"
        root_pkg.mkdir(parents=True, exist_ok=True)
        (root_pkg / "CompositionRootAccess.kt").write_text(
            "package org.evensteven.phone\n"
            "fun f() { pushNotificationManager.startOrUpdate() }\n"
        )
        found = guard.problems(self.root)
        self.assertFalse(
            any("pushNotificationManager member access" in p for p in found), found)

    def test_property_access_adapter_package_allowed(self):
        adapter = (self.root / "app/src/main/java/org/evensteven/phone/push")
        adapter.mkdir(parents=True, exist_ok=True)
        (adapter / "AdapterAccess.kt").write_text(
            "package org.evensteven.phone.push\n"
            "fun f() { pushNotificationManager.startOrUpdate() }\n"
        )
        found = guard.problems(self.root)
        self.assertFalse(
            any("pushNotificationManager member access" in p for p in found), found)

    def test_property_access_commented_out_allowed(self):
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "Commented.kt").write_text(
            "package org.evensteven.phone.service\n"
            "// fun f() { EvenStevenApp.instance.pushNotificationManager.startOrUpdate() }\n"
            "/* pushNotificationManager.stop() */\n"
        )
        found = guard.problems(self.root)
        self.assertFalse(
            any("pushNotificationManager member access" in p for p in found), found)

    def test_property_access_string_mention_allowed(self):
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "Strings.kt").write_text(
            "package org.evensteven.phone.service\n"
            "val s = \"pushNotificationManager.startOrUpdate()\"\n"
        )
        found = guard.problems(self.root)
        self.assertFalse(
            any("pushNotificationManager member access" in p for p in found), found)

    def test_property_access_after_char_literal_quote_fails(self):
        # ccpump defect on #739: a Kotlin char literal '"' used to flip the
        # masker into string state and blank the rest of the file, hiding a
        # real member access behind it (real trigger SettingsSectionLogic.kt
        # `it != '"'`).
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "CharQuote.kt").write_text(
            "package org.evensteven.phone.service\n"
            "fun f() {\n"
            "    val c = '\"'\n"
            "    app.pushNotificationManager.start()\n"
            "}\n"
        )
        self.assert_problem("pushNotificationManager member access")

    def test_property_access_after_escaped_char_literal_fails(self):
        # \\' inside a char literal must not close the region early either.
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "CharEscape.kt").write_text(
            "package org.evensteven.phone.service\n"
            "fun f() {\n"
            "    val c = '\\''\n"
            "    app.pushNotificationManager.stop()\n"
            "}\n"
        )
        self.assert_problem("pushNotificationManager member access")

    def test_property_access_char_literal_mention_allowed(self):
        # A plain char literal must not false-positive on its own.
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "CharOk.kt").write_text(
            "package org.evensteven.phone.service\n"
            "val sep = '\"'\n"
            "val ok = 1\n"
        )
        found = guard.problems(self.root)
        self.assertFalse(
            any("pushNotificationManager member access" in p for p in found), found)

    def test_property_access_multiline_member_fails(self):
        # Adversarial: the token and the dot on separate lines must not evade
        # the member-access scan (line-by-line regex misses it).
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "Multiline.kt").write_text(
            "package org.evensteven.phone.service\n"
            "fun f() {\n"
            "    EvenStevenApp.instance.pushNotificationManager\n"
            "        .startOrUpdate()\n"
            "}\n"
        )
        self.assert_problem("pushNotificationManager member access")

    def test_property_access_safecall_fails(self):
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "Safecall.kt").write_text(
            "package org.evensteven.phone.service\n"
            "fun f() { app.pushNotificationManager?.handleIncomingPushWake() }\n"
        )
        self.assert_problem("pushNotificationManager member access")

    def test_property_access_notnull_assert_fails(self):
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "Notnull.kt").write_text(
            "package org.evensteven.phone.service\n"
            "fun f() { pushNotificationManager!!.stop() }\n"
        )
        self.assert_problem("pushNotificationManager member access")

    def test_property_access_value_in_parens_chain_allowed(self):
        # The dot belongs to the outer expression, not to the manager value:
        # only whitespace may sit between token and dot.
        core = (self.root / "app/src/main/java/org/evensteven/phone/service")
        core.mkdir(parents=True, exist_ok=True)
        (core / "ParensChain.kt").write_text(
            "package org.evensteven.phone.service\n"
            "val x = listOf(pushNotificationManager)\n"
            "    .first()\n"
        )
        found = guard.problems(self.root)
        self.assertFalse(
            any("pushNotificationManager member access" in p for p in found), found)

    def test_property_access_multiline_safecall_fails(self):
        core = (self.root / "app/src/main/java/org/evensteven/phone/ui")
        core.mkdir(parents=True, exist_ok=True)
        (core / "MultilineSafe.kt").write_text(
            "package org.evensteven.phone.ui\n"
            "fun f() {\n"
            "    app.pushNotificationManager\n"
            "        ?.handleIncomingPushWake()\n"
            "}\n"
        )
        self.assert_problem("pushNotificationManager member access")

    def test_resurrected_manager_in_app_fails(self):
        (
            self.root / "app/src/main/java/org/evensteven/phone/push/PushNotificationManager.kt"
        ).write_text("package org.evensteven.phone.push\n")
        self.assert_problem("moved file still in app")

    def test_resurrected_protocol_in_app_fails(self):
        (self.root / "app/src/main/java/org/evensteven/phone/push/UnifiedPushProtocol.kt").write_text(
            "package org.evensteven.phone.push\n"
        )
        self.assert_problem("moved file still in app")

    def test_push_receiver_back_in_app_manifest_fails(self):
        self.edit(
            APP_MANIFEST,
            "</application>",
            '    <receiver android:name=".push.UnifiedPushReceiver" '
            'android:exported="true" />\n'
            "    </application>",
        )
        self.assert_problem("still declared in app")

    def test_unifiedpush_query_back_in_app_manifest_fails(self):
        self.edit(
            APP_MANIFEST,
            "</queries>",
            '    <intent>\n'
            '            <action android:name="org.unifiedpush.android.distributor.REGISTER" />\n'
            "        </intent>\n"
            "    </queries>",
        )
        self.assert_problem("REGISTER query still declared in app")

    # -- merged manifest ----------------------------------------------

    def test_merged_manifest_is_green(self):
        self.assertEqual(guard.merged_problems(self.write_merged()), [])

    def test_merged_manifest_missing_fails(self):
        self.assertTrue(
            guard.merged_problems(self.root / "does-not-exist.xml")
        )

    def test_merged_manifest_duplicate_receiver_fails(self):
        duplicate = (
            '<receiver android:name="org.evensteven.phone.push.UnifiedPushReceiver" '
            'android:exported="true" />'
        )
        path = self.write_merged(
            MERGED_TEMPLATE.replace("</application>", duplicate + "\n</application>")
        )
        found = guard.merged_problems(path)
        self.assertTrue(any("expected exactly one" in line for line in found), found)

    def test_merged_manifest_firebase_back_fails(self):
        path = self.write_merged(
            MERGED_TEMPLATE.replace(
                "</application>",
                '<service android:name="org.linphone.core.tools.firebase.FirebaseMessaging" />\n'
                "</application>",
            )
        )
        found = guard.merged_problems(path)
        self.assertTrue(any("must stay removed" in line for line in found), found)

    def test_merged_manifest_wrong_action_fails(self):
        path = self.write_merged(
            MERGED_TEMPLATE.replace(
                "org.unifiedpush.android.connector.MESSAGE",
                "org.unifiedpush.android.connector.UNKNOWN",
            )
        )
        found = guard.merged_problems(path)
        self.assertTrue(any("action set" in line for line in found), found)

    def test_merged_manifest_service_type_fails(self):
        path = self.write_merged(
            MERGED_TEMPLATE.replace(
                'android:name="org.evensteven.phone.push.RaiseToForegroundService"',
                'android:name="org.evensteven.phone.push.RaiseToForegroundService"\n'
                '            android:foregroundServiceType="dataSync"',
            )
        )
        found = guard.merged_problems(path)
        self.assertTrue(any("foregroundServiceType" in line for line in found), found)

    def test_merged_manifest_tailscale_query_lost_fails(self):
        path = self.write_merged(
            MERGED_TEMPLATE.replace(
                '<package android:name="com.tailscale.ipn" />', ""
            )
        )
        found = guard.merged_problems(path)
        self.assertTrue(any("Tailscale package query" in line for line in found), found)

    def test_app_manifest_fcm_service_fails(self):
        # Google-slice exact-set equivalent: no FCM messaging service may be
        # declared in the app (the Linphone removal entry excepted).
        self.edit(
            APP_MANIFEST,
            "</application>",
            '    <service android:name="org.evensteven.phone.googlepush.EvenStevenFirebaseMessagingService" />\n'
            "    </application>",
        )
        self.assert_problem("FCM messaging service still declared in app")

    def test_merged_manifest_fcm_service_fails(self):
        # Any FOREIGN FCM messaging service must not merge; the Google module's
        # own owner service is exempt (it merges legitimately in the
        # -PgooglePush variant).
        path = self.write_merged(
            MERGED_TEMPLATE.replace(
                "</application>",
                '<service android:name="com.example.ForeignFirebaseMessagingService" />\n'
                "</application>",
            )
        )
        found = guard.merged_problems(path)
        self.assertTrue(any("must not merge" in line for line in found), found)

    def test_merged_manifest_owner_fcm_service_allowed(self):
        # #670 checker fix: the owner module's EvenStevenFirebaseMessagingService
        # merges legitimately in the -PgooglePush variant and must not trip the
        # merged-manifest FCM confinement.
        path = self.write_merged(
            MERGED_TEMPLATE.replace(
                "</application>",
                '<service android:name="org.evensteven.phone.googlepush.EvenStevenFirebaseMessagingService" />\n'
                "</application>",
            )
        )
        found = guard.merged_problems(path)
        self.assertFalse(any("must not merge" in line for line in found), found)


if __name__ == "__main__":
    unittest.main()
