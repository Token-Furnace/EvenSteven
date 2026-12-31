package org.evensteven.phone.ui.messages

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1103 ongoing leg wiring pins: the lost-SMS-role notice renders on the
 * Messages tab with the role offer, and a restored role clears the dismiss so
 * the next loss re-shows it (persistent across role losses).
 */
class SmsRoleLostNoticeWiringTest {

    private fun source(name: String) = listOf(
        File("src/main/java/org/evensteven/phone/$name"),
        File("app/src/main/java/org/evensteven/phone/$name"),
    ).first { it.exists() }.readText()

    @Test
    fun approvedSettingsAndMessagesWordingRemainDistinct() {
        val strings = listOf(File("src/main/res/values/strings.xml"), File("app/src/main/res/values/strings.xml"))
            .first { it.isFile }.readText()
        fun expect(key: String, value: String) =
            assertTrue(key, strings.contains("""<string name="$key">$value</string>"""))
        expect("sms_role_title", "Set EvenSteven as default texting app")
        expect("sms_role_subtitle", "Needed for texts on your SIM")
        expect("sms_role_action", "Set default")
        expect("sms_role_refused_title", "EvenSteven is not the default texting app")
        expect("messages_state3_title", "SIM texts not shown. EvenSteven is not the default texting app")
        expect("role_refused_more_info", "If Android blocked it: in App info, tap the three-dot menu, then Allow restricted settings. Then tap Set default again.")
        expect("role_refused_more_info_result", "Android returned: %1\$s")
    }

    @Test
    fun translatedTextingActionsMatchTheInstructions() {
        val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
        val translations = res.listFiles().orEmpty()
            .filter { it.name.startsWith("values-") }
            .map { File(it, "strings.xml") }
            .filter { it.isFile && it.readText().contains("name=\"role_refused_more_info\"") }
        assertTrue(translations.isNotEmpty())
        for (file in translations) {
            val strings = file.readText()
            fun text(key: String): String {
                val start = """<string name="$key">"""
                return strings.substringAfter(start, "").substringBefore("</string>", "").also {
                    assertTrue("$file $key", it.isNotBlank())
                }
            }
            assertTrue(file.path, text("sms_role_title").contains("EvenSteven"))
            assertFalse(file.path, text("sms_role_subtitle").startsWith("Optional."))
            assertTrue(file.path, text("role_refused_more_info").contains(text("sms_role_action")))
        }
    }

    @Test
    fun theMessagesTabComposesTheNoticeWithTheRoleOffer() {
        val tab = source("ui/MainActivity.kt")
            .substringAfter("MainTab.MESSAGES -> Column {")
            .substringBefore("WithMessageStoreNotice(app.voipMessageRepository)")
        assertTrue(tab.contains("SmsRoleLostNotice("))
        assertTrue(tab.contains("action = smsRoleAction"))
        assertTrue(tab.contains("accountsExist = accountsExist"))
        assertTrue(tab.contains("onRequestSmsRole = requestSmsRoleInMessages,"))
        assertTrue(tab.contains("onDismiss = { smsRoleLostNoticeDismissed = true }"))
    }

    @Test
    fun accountsExistIsReDerivedFromTheDevice() {
        val tab = source("ui/MainActivity.kt")
        assertTrue(tab.contains("val accountsExist = remember(smsRoleAction, carrierVersion, accountsTick)"))
        assertTrue(tab.contains("accountsTick++"))
        assertTrue(tab.contains("simOrPhoneAccountsExist(context)"))
    }

    @Test
    fun settingsUsesSmsRefusalFeedbackFromTheReturnedRoleAndResult() {
        val main = source("ui/MainActivity.kt")
        val launcherStart = main.indexOf("val smsRoleLauncher")
        val launcherEnd = main.indexOf("// Camera permission", launcherStart)
        assertTrue(launcherStart >= 0 && launcherEnd > launcherStart)
        val launcher = main.substring(launcherStart, launcherEnd)
        assertTrue(launcher.contains("smsRoleRefusalRequestReturned("))
        assertTrue(launcher.contains("roleResultLabel(result.resultCode)"))
        assertTrue(launcher.contains("SmsRoleSupportHolder.actionFor(context)"))
        assertTrue(main.contains("smsRoleRefusalFeedback =\n                            org.evensteven.phone.ui.messages.smsRoleRefusalRequestStarted(smsRoleAskedInMessages)"))
        assertTrue(main.contains("onRequestSmsRole = requestSmsRole,"))
        assertTrue(main.contains("val requestSmsRole: () -> Unit = remember(roleConsentGate)"))
        assertTrue(main.contains("roleConsentGate.request(RoleConsent.TEXTS)"))
        assertTrue(main.contains("RoleConsent.TEXTS -> launchSmsRoleRequest()"))

        val sheet = source("ui/settings/LinesAndSettingsSheet.kt")
        val bannerStart = sheet.indexOf("item(key = \"sms_role\"")
        val bannerEnd = sheet.indexOf("if (sipAccounts.any", bannerStart)
        assertTrue(bannerStart >= 0 && bannerEnd > bannerStart)
        val smsItem = sheet.substring(bannerStart, bannerEnd)
        assertTrue(smsItem.contains("SmsRoleBanner("))
        assertTrue(smsItem.contains("smsRoleRefusalIsVisible("))
        assertTrue(smsItem.contains("RoleRefusedCard("))
        assertTrue(smsItem.contains("titleRes = R.string.sms_role_refused_title"))
        assertTrue(smsItem.contains("returnedResult = smsRoleRefusalFeedback.returnedResult"))
        assertFalse(smsItem.contains("SmsRoleLostNotice("))
    }

    /** #1689: a refusal after "Set default" on the Messages tab is shown on that tab. */
    @Test
    fun messagesShowsTheApprovedRefusalCardForItsOwnRequest() {
        val main = source("ui/MainActivity.kt")
        val tab = main.substringAfter("WithMessageStoreNotice(app.voipMessageRepository) { MessagesTab(")
            .substringBefore("onComposeNew = ")
        assertTrue(tab.contains("onRequestSmsRole = requestSmsRoleInMessages,"))
        assertTrue(tab.contains("smsRoleRefusalIsVisibleInMessages("))
        assertTrue(tab.contains("RoleRefusedCard("))
        assertTrue(tab.contains("titleRes = R.string.sms_role_refused_title"))
        assertTrue(tab.contains("returnedResult = smsRoleRefusalFeedback.returnedResult"))
        assertTrue(tab.contains("onDismiss = dismissSmsRoleRefusal"))
        assertTrue(main.contains("askedInMessages = smsRoleRefusalFeedback.askedInMessages"))
        val inMessages = main.substringAfter("val requestSmsRoleInMessages").substringBefore("\n    }")
        assertTrue(inMessages.contains("smsRoleAskedInMessages = true"))
        val elsewhere = main.substringAfter("val requestSmsRole:").substringBefore("\n    }")
        assertTrue(elsewhere.contains("smsRoleAskedInMessages = false"))
    }

    @Test
    fun aRestoredRoleClearsTheDismissSoTheNoticeComesBack() {
        val tab = source("ui/MainActivity.kt")
        val start = tab.indexOf("LaunchedEffect(smsRoleAction) {")
        val end = tab.indexOf("\n    }", start)
        assertTrue(start >= 0 && end > start)
        val effect = tab.substring(start, end)
        assertTrue(effect.contains("smsRoleRefusalFeedback = smsRoleRefusalFeedback.onRoleObserved(smsRoleAction)"))
        assertTrue(effect.contains("ALREADY_HELD"))
        assertTrue(effect.contains("smsRoleLostNoticeDismissed = false"))
    }
}
