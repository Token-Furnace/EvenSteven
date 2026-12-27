"""Tests for check_ui_module.py (#20 boundary guard).

Hermetic: tempfile copies of the real :ui module and app ui package are
mutated only inside the copy; the real tree is also checked read-only.
Mutation cases must genuinely fail `problems`.
"""

import shutil
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
sys.path.insert(0, str(HERE))
import check_ui_module as uimod  # noqa: E402

UI_HOME = "ui/src/main/java/org/evensteven/phone/ui"
APP_UI = "app/src/main/java/org/evensteven/phone/ui"


def copy_tree(dest):
    dest = Path(dest)
    shutil.copytree(ROOT / "ui", dest / "ui")
    shutil.copytree(ROOT / "app/src/main/java/org/evensteven/phone/ui", dest / APP_UI)
    for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / rel, target)
    return dest


class UiModuleBoundary(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="uimod-")
        self.root = copy_tree(self.tmp)
        self.assertEqual(uimod.problems(self.root), [])

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def mutate(self, rel, old, new):
        p = self.root / rel
        text = p.read_text(encoding="utf-8")
        self.assertIn(old, text)
        p.write_text(text.replace(old, new, 1), encoding="utf-8")

    def test_real_tree_clean(self):
        self.assertEqual(uimod.problems(ROOT), [])

    def test_app_only_import_fails(self):
        self.mutate(
            f"{UI_HOME}/MainNavigationState.kt",
            "import org.evensteven.phone.model.LineTransportKind",
            "import org.evensteven.phone.model.LineTransportKind\nimport org.evensteven.phone.diagnostics.EvenStevenEvents",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_app_symbol_import_fails(self):
        self.mutate(
            f"{UI_HOME}/MainPermissionDecisions.kt",
            "package org.evensteven.phone.ui",
            "package org.evensteven.phone.ui\nimport org.evensteven.phone.EvenStevenApp",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_outside_allowlist_org_import_fails(self):
        self.mutate(
            f"{UI_HOME}/MainIntentRouting.kt",
            "package org.evensteven.phone.ui",
            "package org.evensteven.phone.ui\nimport org.evensteven.feature.FeatureAction",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_sip_sdk_import_fails(self):
        self.mutate(
            f"{UI_HOME}/MainNavigationState.kt",
            "import org.evensteven.phone.model.LineTransportKind",
            "import org.evensteven.phone.model.LineTransportKind\nimport org.linphone.core.LinphoneCore",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_baresip_import_fails(self):
        self.mutate(
            f"{UI_HOME}/MainNavigationState.kt",
            "import org.evensteven.phone.model.LineTransportKind",
            "import org.evensteven.phone.model.LineTransportKind\nimport org.evensteven.phone.sip.baresip.BaresipSipEngine",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_project_dep_outside_allowlist_fails(self):
        self.mutate("ui/build.gradle.kts", 'api(project(":core-model"))', 'api(project(":data"))')
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_engine_artifact_fails(self):
        self.mutate(
            "ui/build.gradle.kts",
            "testImplementation(libs.junit)",
            'testImplementation(libs.junit)\n    implementation(libs.linphone.sdk)',
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_unwired_module_fails(self):
        self.mutate("app/build.gradle.kts", 'implementation(project(":ui"))', '// implementation(project(":ui"))')
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_settings_include_removed_fails(self):
        self.mutate("settings.gradle.kts", '":ui")', '":ui-x")')
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_resurrection_fails(self):
        p = self.root / APP_UI / "MainActivity.kt"
        text = p.read_text(encoding="utf-8")
        marker = "private fun hasPermission("
        self.assertIn(marker, text)
        p.write_text(
            text.replace(
                marker,
                "data class MainNavigationState(\n    val tab: Int = 0\n)\n\n" + marker,
                1,
            ),
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_nested_resurrection_fails(self):
        p = self.root / APP_UI / "MainActivity.kt"
        text = p.read_text(encoding="utf-8")
        marker = "private fun hasPermission("
        p.write_text(
            text.replace(
                marker,
                "object LegacyNavShim {\n    data class MainNavigationState(val tab: Int = 0)\n}\n\n" + marker,
                1,
            ),
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_indented_app_only_import_fails(self):
        self.mutate(
            f"{UI_HOME}/MainNavigationState.kt",
            "import org.evensteven.phone.model.LineTransportKind",
            "import org.evensteven.phone.model.LineTransportKind\n    import org.evensteven.phone.diagnostics.EvenStevenEvents",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_fully_qualified_engine_ref_fails(self):
        self.mutate(
            f"{UI_HOME}/MainNavigationState.kt",
            "package org.evensteven.phone.ui",
            "package org.evensteven.phone.ui\nprivate val engineFqn = org.evensteven.phone.sip.baresip.BaresipSipEngine::class.qualifiedName",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_res_dir_leak_fails(self):
        (self.root / "ui/src/main/res/values").mkdir(parents=True)
        (self.root / "ui/src/main/res/values/strings.xml").write_text(
            "<resources><string name=\"sneaky\">x</string></resources>", encoding="utf-8")
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_manifest_permission_fails(self):
        self.mutate(
            "ui/src/main/AndroidManifest.xml",
            "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" />",
            "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"><uses-permission android:name=\"android.permission.RECORD_AUDIO\" /></manifest>",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_dynamic_project_dep_fails(self):
        self.mutate(
            "ui/build.gradle.kts",
            "api(project(\":core-model\"))",
            'val sneaky = ":data"\n    implementation(project(sneaky))',
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_apply_from_injection_fails(self):
        self.mutate(
            "ui/build.gradle.kts",
            "api(project(\":core-model\"))",
            'api(project(":core-model"))\n    apply(from = "sneaky.gradle.kts")',
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_kotlin_root_resurrection_fails(self):
        shim = self.root / "app/src/main/kotlin/org/evensteven/phone/ui/Shim.kt"
        shim.parent.mkdir(parents=True, exist_ok=True)
        shim.write_text(
            "package org.evensteven.phone.ui\n\ndata class MainNavigationState(val tab: Int = 0)\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_kotlin_root_leak_in_ui_module_fails(self):
        # ccpump #888: ui/src/main/kotlin compiles too — leaks there must fail.
        sneaky = self.root / "ui/src/main/kotlin/org/evensteven/phone/ui/Sneaky.kt"
        sneaky.parent.mkdir(parents=True, exist_ok=True)
        sneaky.write_text(
            "package org.evensteven.phone.ui\n\n"
            "import org.evensteven.phone.service.SipForegroundService\n"
            "import org.linphone.core.LinphoneCore\n\n"
            "val sneaky = LinphoneCore::class\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_missing_home_file_fails(self):
        (self.root / UI_HOME / "MainNavigationState.kt").unlink()
        self.assertNotEqual(uimod.problems(self.root), [])

    # ---- #20 slice 2: de-resourced labelRes anti-reintroduction (check 9) ----

    def test_labelres_extension_reintroduction_fails(self):
        p = self.root / APP_UI / "RecentsTab.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(
            text + "\nval RegistrationState.labelRes: Int get() = 0\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_labelres_usage_reintroduction_fails(self):
        p = self.root / APP_UI / "RecentsTab.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(
            text + "\nval sneaky = RegistrationState.UNREGISTERED.labelRes\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_nameres_usage_reintroduction_fails(self):
        p = self.root / APP_UI / "RecentsTab.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(
            text + "\nval sneaky = preset.nameRes\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_wordres_usage_reintroduction_fails(self):
        p = self.root / APP_UI / "RecentsTab.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(
            text + "\nval sneaky = rec.direction.wordRes\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_labelres_resolver_fun_reintroduction_fails(self):
        p = self.root / APP_UI / "RecentsTab.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(
            text + "\nfun sneakyLabelRes(key: String): Int = 0\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_labelres_wildcard_import_reintroduction_fails(self):
        p = self.root / APP_UI / "RecentsTab.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(
            text + "\nimport org.evensteven.phone.model.labelRes\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_removed_mapper_fun_call_reintroduction_fails(self):
        p = self.root / APP_UI / "RecentsTab.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(
            text + "\nval sneaky = recentsDirectionWordRes(CallDirection.INCOMING)\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    # ccpump #892 c3 defects 1-2 --------------------------------------------
    def test_suspend_resolver_fun_reintroduction_fails(self):
        p = self.root / APP_UI / "RecentsTab.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(text + "\ninternal suspend fun sneakyLabelRes(key: String): Int = 0\n", encoding="utf-8")
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_override_resolver_fun_reintroduction_fails(self):
        p = self.root / APP_UI / "RecentsTab.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(text + "\noverride fun sneakyLabelRes(key: String): Int = 0\n", encoding="utf-8")
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_annotation_resolver_fun_reintroduction_fails(self):
        p = self.root / APP_UI / "RecentsTab.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(text + "\n@StringRes fun sneakyLabelRes(key: String): Int = 0\n", encoding="utf-8")
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_labelres_mention_in_comment_stays_clean(self):
        p = self.root / APP_UI / "RecentsTab.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(text + "\n// old: registrationState.labelRes\n", encoding="utf-8")
        self.assertEqual(uimod.problems(self.root), [])

    def test_extension_receiver_resolver_fun_fails(self):
        # ccpump #892 c3-r3: extension-function form hides the name after fun.
        p = self.root / APP_UI / "RecentsTab.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(text + "\nfun RegistrationState.sneakyLabelRes(): Int = 0\n", encoding="utf-8")
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_same_line_resurrection_is_caught(self):
        # A same-line resurrection must not be hidden by any carve-out. The
        # retired Socks5TlsDialer.FailureCategory no longer exists in main, so
        # there is no legitimate exemption; probe the active boundary with a
        # RegistrationState.labelRes resurrection.
        p = self.root / APP_UI / "RecentsTab.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(
            text + "\nval x = state.labelRes; val y = other.labelRes\n",
            encoding="utf-8",
        )
        problems = uimod.problems(self.root)
        self.assertTrue(any("labelRes/nameRes/wordRes reintroduction" in p for p in problems), problems)
        self.assertTrue(any("other.labelRes" in p for p in problems), problems)

    # ---- #20 slice 3 part G: seam boundary guard extension ----------------

    def test_seam_project_dep_outside_allowlist_fails(self):
        self.mutate(
            "ui/build.gradle.kts",
            'implementation(project(":feature-api"))',
            'implementation(project(":feature-push-android"))',
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_app_only_fq_without_import_fails(self):
        self.mutate(
            f"{UI_HOME}/MainNavigationState.kt",
            "package org.evensteven.phone.ui",
            "package org.evensteven.phone.ui\n"
            "private val fqSip = org.evensteven.phone.service.SipForegroundService::class.simpleName",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_typealias_app_only_fq_fails(self):
        self.mutate(
            f"{UI_HOME}/MainNavigationState.kt",
            "package org.evensteven.phone.ui",
            "package org.evensteven.phone.ui\n"
            "typealias T = org.evensteven.phone.sms.CarrierSmsHistoryHolder",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_classforname_app_only_fq_fails(self):
        self.mutate(
            f"{UI_HOME}/MainNavigationState.kt",
            "package org.evensteven.phone.ui",
            'package org.evensteven.phone.ui\n'
            'val cn = Class.forName("org.evensteven.phone.service.SipForegroundService")',
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_app_only_fq_comment_mention_stays_clean(self):
        p = self.root / UI_HOME / "MainNavigationState.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(text + "\n// old mention org.evensteven.phone.ring.RingPolicy\n", encoding="utf-8")
        self.assertEqual(uimod.problems(self.root), [])

    def test_app_only_fq_kdoc_link_stays_clean(self):
        p = self.root / UI_HOME / "MainNavigationState.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(
            text + "\n/**\n * KDoc [org.evensteven.phone.ring.RingPolicy] link\n */\n",
            encoding="utf-8",
        )
        self.assertEqual(uimod.problems(self.root), [])

    def test_fun_interface_resurrection_fails(self):
        p = self.root / APP_UI / "MainActivity.kt"
        text = p.read_text(encoding="utf-8")
        marker = "private fun hasPermission("
        self.assertIn(marker, text)
        p.write_text(
            text.replace(
                marker,
                "fun interface MainNavigationState { fun tab(): Int }\n\n" + marker,
                1,
            ),
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_seam_dup_ring_decl_resurrection_fails(self):
        dup = self.root / "app/src/main/java/org/evensteven/phone/ring/SeamDup.kt"
        dup.parent.mkdir(parents=True, exist_ok=True)
        dup.write_text(
            "package org.evensteven.phone.ring\n\ndata class AccountRingSettings(val tone: String)\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_seam_iface_resurrection_fails(self):
        dup = self.root / "app/src/main/java/org/evensteven/phone/appseam/SeamDup.kt"
        dup.parent.mkdir(parents=True, exist_ok=True)
        dup.write_text(
            "package org.evensteven.phone.appseam\n\nfun interface ForegroundServiceStarter { fun start(): Boolean }\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_seam_allowlisted_import_clean(self):
        self.mutate(
            f"{UI_HOME}/seam/SeamNotificationTarget.kt",
            "package org.evensteven.phone.ui.seam",
            "package org.evensteven.phone.ui.seam\n"
            "import org.evensteven.phone.telecom.cellularActionUri",
        )
        self.assertEqual(uimod.problems(self.root), [])

    def test_seam_allowlist_outside_symbol_fails(self):
        self.mutate(
            f"{UI_HOME}/seam/SeamNotificationTarget.kt",
            "package org.evensteven.phone.ui.seam",
            "package org.evensteven.phone.ui.seam\nimport org.evensteven.remotecontrol.OtherSym",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    # ---- #20 slice 5: InCallEventSites/InCallTags moved to :ui incall home ----

    def test_incall_sites_resurrection_fails(self):
        p = self.root / APP_UI / "incall/InCallControlTile.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(text + "\nobject InCallEventSites\n", encoding="utf-8")
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_incall_tags_resurrection_fails(self):
        p = self.root / APP_UI / "incall/InCallActivity.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(text + "\nobject InCallTags\n", encoding="utf-8")
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_incall_sites_nested_resurrection_fails(self):
        p = self.root / APP_UI / "incall/InCallScreen.kt"
        text = p.read_text(encoding="utf-8")
        p.write_text(
            text + "\nobject IncallShim {\n    object InCallEventSites\n}\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_incall_home_missing_declaration_fails(self):
        self.mutate(
            f"{UI_HOME}/incall/InCallEventSites.kt",
            "object InCallTags {",
            "object InCallTagsRenamed {",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_incall_home_file_missing_fails(self):
        (self.root / UI_HOME / "incall/InCallEventSites.kt").unlink()
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_incall_textdeduper_allowlisted_import_clean(self):
        self.mutate(
            f"{UI_HOME}/seam/EvenStevenEventSinkSeam.kt",
            "package org.evensteven.phone.ui.seam",
            "package org.evensteven.phone.ui.seam\n"
            "import org.evensteven.events.EvenStevenTextDeduper",
        )
        self.assertEqual(uimod.problems(self.root), [])

    def test_incall_remotecontrol_prefix_symbol_fails(self):
        self.mutate(
            f"{UI_HOME}/seam/EvenStevenEventSinkSeam.kt",
            "package org.evensteven.phone.ui.seam",
            "package org.evensteven.phone.ui.seam\n"
            "import org.evensteven.events.EvenStevenTextDeduperX",
        )
        self.assertNotEqual(uimod.problems(self.root), [])


class ScreenEventSinkBan(unittest.TestCase):
    """#20 slice 4 check 13: migrated screens emit only through the injected
    EvenStevenEventSinkSeam; direct EvenStevenEvents references are banned
    (comment-stripped, so KDoc stays exempt)."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="uimod-sink-")
        self.root = copy_tree(self.tmp)
        self.assertEqual(uimod.problems(self.root), [])

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def mutate(self, rel, old, new):
        p = self.root / rel
        text = p.read_text(encoding="utf-8")
        self.assertIn(old, text)
        p.write_text(text.replace(old, new, 1), encoding="utf-8")

    def test_screen_events_import_fails(self):
        self.mutate(
            f"{APP_UI}/contacts/ContactCardSheet.kt",
            "import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam",
            "import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam\n"
            "import org.evensteven.phone.diagnostics.EvenStevenEvents",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_screen_events_fully_qualified_fails(self):
        self.mutate(
            f"{APP_UI}/messages/MessagesTab.kt",
            'eventsSink.text(kind = "toast", text = notSent)',
            'org.evensteven.phone.diagnostics.EvenStevenEvents.text(kind = "toast", text = notSent)',
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_screen_events_simple_name_call_fails(self):
        self.mutate(
            f"{APP_UI}/incall/InCallScreen.kt",
            'eventsSink.press(InCallTags.ANSWER_VIDEO, before = "phase=${call.phase.name}")',
            'EvenStevenEvents.press(InCallTags.ANSWER_VIDEO, before = "phase=${call.phase.name}")',
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_screen_events_alias_import_fails(self):
        self.mutate(
            f"{APP_UI}/settings/MailboxRow.kt",
            "import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam",
            "import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam\n"
            "import org.evensteven.phone.diagnostics.EvenStevenEvents as ESE",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_screen_events_dispatcher_fq_fails(self):
        self.mutate(
            f"{APP_UI}/incall/InCallControlTile.kt",
            "dispatcher = eventsSink.dispatcher,",
            "dispatcher = org.evensteven.phone.diagnostics.EvenStevenEvents.dispatcher,",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_screen_events_comment_mention_stays_clean(self):
        self.mutate(
            f"{APP_UI}/contacts/ContactCardSheet.kt",
            "eventsSink: EvenStevenEventSinkSeam,",
            "eventsSink: EvenStevenEventSinkSeam, // EvenStevenEvents stays behind the seam",
        )
        self.assertEqual(uimod.problems(self.root), [])


class EvenStevenAppBan(unittest.TestCase):
    """#20 slice 6 check 14: migrated settings-family screens carry no
    EvenStevenApp reference; hosts keep it (composition root)."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="uimod-app-")
        self.root = copy_tree(self.tmp)
        self.assertEqual(uimod.problems(self.root), [])

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def mutate(self, rel, old, new):
        p = self.root / rel
        text = p.read_text(encoding="utf-8")
        self.assertIn(old, text)
        p.write_text(text.replace(old, new, 1), encoding="utf-8")

    def test_app_import_resurrection_fails(self):
        self.mutate(
            f"{APP_UI}/settings/MailboxRow.kt",
            "import org.evensteven.phone.ui.seam.SipAccountSeam",
            "import org.evensteven.phone.ui.seam.SipAccountSeam\n"
            "import org.evensteven.phone.EvenStevenApp",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_app_fully_qualified_resurrection_fails(self):
        self.mutate(
            f"{APP_UI}/settings/VoipMsDidRow.kt",
            "sipAccounts.getVoipMsDid(account.id)",
            "org.evensteven.phone.EvenStevenApp.instance.sipAccountRepository.getVoipMsDid(account.id)",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_app_simple_name_resurrection_fails(self):
        self.mutate(
            f"{APP_UI}/settings/VoipMsTokenRow.kt",
            "sipAccounts.voipMsToken(account.id)",
            "EvenStevenApp.instance.sipAccountRepository.getVoipMsTokens()[account.id]",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_app_remember_resurrection_fails(self):
        self.mutate(
            f"{APP_UI}/settings/LinesAndSettingsSheet.kt",
            "val ringSettings by ringSettingsSeam.settings.collectAsState()",
            "val ringSettings by EvenStevenApp.instance.ringSettingsRepository.settings.collectAsState()",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_app_alias_import_resurrection_fails(self):
        self.mutate(
            f"{APP_UI}/settings/MessageServerRow.kt",
            "import org.evensteven.phone.ui.seam.ProviderMessagesSeam",
            "import org.evensteven.phone.ui.seam.ProviderMessagesSeam\n"
            "import org.evensteven.phone.EvenStevenApp as ESA",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_app_comment_mention_stays_clean(self):
        self.mutate(
            f"{APP_UI}/settings/LineStoreNotice.kt",
            "fun LineStoreNotice(sipAccounts: SipAccountSeam,",
            "fun LineStoreNotice(sipAccounts: SipAccountSeam, // EvenStevenApp stays behind seams",
        )
        self.assertEqual(uimod.problems(self.root), [])

    def test_host_mainactivity_keeps_app_stays_clean(self):
        self.mutate(
            f"{APP_UI}/MainActivity.kt",
            "val app = EvenStevenApp.instance",
            "val app = EvenStevenApp.instance // host composition root",
        )
        self.assertEqual(uimod.problems(self.root), [])

    def test_host_incallactivity_keeps_app_stays_clean(self):
        self.mutate(
            f"{APP_UI}/incall/InCallActivity.kt",
            "val app = EvenStevenApp.instance",
            "val app = EvenStevenApp.instance // incall host",
        )
        self.assertEqual(uimod.problems(self.root), [])

    def test_outofscope_messagestab_blocker_stays_clean(self):
        self.mutate(
            f"{APP_UI}/messages/MessagesTab.kt",
            "val app = org.evensteven.phone.EvenStevenApp.instance",
            "val app = org.evensteven.phone.EvenStevenApp.instance // out-of-scope blocker",
        )
        self.assertEqual(uimod.problems(self.root), [])

    def test_appseam_import_in_migrated_screen_fails(self):
        self.mutate(
            f"{APP_UI}/settings/MailboxRow.kt",
            "import org.evensteven.phone.ui.seam.SipAccountSeam",
            "import org.evensteven.phone.ui.seam.SipAccountSeam\n"
            "import org.evensteven.phone.appseam.AppSeamSipAccount",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_appseam_typealias_in_screen_fails(self):
        self.mutate(
            f"{APP_UI}/settings/MailboxRow.kt",
            "import org.evensteven.phone.ui.seam.SipAccountSeam",
            "import org.evensteven.phone.ui.seam.SipAccountSeam\n"
            "typealias SipAlias = org.evensteven.phone.appseam.AppSeamSipAccount",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_appseam_comment_mention_stays_clean(self):
        self.mutate(
            f"{APP_UI}/settings/MailboxRow.kt",
            "import org.evensteven.phone.ui.seam.SipAccountSeam",
            "import org.evensteven.phone.ui.seam.SipAccountSeam // appseam stays behind seams",
        )
        self.assertEqual(uimod.problems(self.root), [])

    def test_appseam_host_mainactivity_import_stays_clean(self):
        self.mutate(
            f"{APP_UI}/MainActivity.kt",
            "import org.evensteven.phone.appseam.AppSeamBackup",
            "import org.evensteven.phone.appseam.AppSeamBackup as HostBackup",
        )
        self.assertEqual(uimod.problems(self.root), [])

    def test_appseam_typealias_appside_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/appseam/ESABan.kt"
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(
            "package org.evensteven.phone.appseam\n\n"
            "typealias ESA = org.evensteven.phone.EvenStevenApp\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_appseam_typealias_simple_name_appside_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/appseam/ESASimple.kt"
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(
            "package org.evensteven.phone.appseam\n\nimport org.evensteven.phone.EvenStevenApp\n"
            "typealias ESA = EvenStevenApp\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])

    def test_appseam_typealias_comment_mention_appside_stays_clean(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/appseam/ESAComment.kt"
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(
            "package org.evensteven.phone.appseam\n\n"
            "// typealias ESA = org.evensteven.phone.EvenStevenApp is banned\n",
            encoding="utf-8",
        )
        self.assertEqual(uimod.problems(self.root), [])

    def test_seam_iface_resurrection_appside_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/appseam/ResurrectedSeam.kt"
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(
            "package org.evensteven.phone.appseam\n\ninterface SipAccountSeam {\n"
            "    fun getAccounts(): List<org.evensteven.phone.model.SipAccount>\n}\n",
            encoding="utf-8",
        )
        self.assertNotEqual(uimod.problems(self.root), [])


if __name__ == "__main__":
    unittest.main()
