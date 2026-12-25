package org.evensteven.phone.ui.messages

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
    fun theMessagesTabComposesTheNoticeWithTheRoleOffer() {
        val tab = source("ui/MainActivity.kt")
            .substringAfter("MainTab.MESSAGES -> Column {")
            .substringBefore("WithMessageStoreNotice(app.voipMessageRepository)")
        assertTrue(tab.contains("SmsRoleLostNotice("))
        assertTrue(tab.contains("action = smsRoleAction"))
        assertTrue(tab.contains("accountsExist = accountsExist"))
        assertTrue(tab.contains("onRequestSmsRole = requestSmsRole"))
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
    fun aRestoredRoleClearsTheDismissSoTheNoticeComesBack() {
        val tab = source("ui/MainActivity.kt")
        val effect = tab.substringAfter("LaunchedEffect(smsRoleAction) {")
            .substringBefore("\n    }")
        assertTrue(effect.contains("ALREADY_HELD"))
        assertTrue(effect.contains("smsRoleLostNoticeDismissed = false"))
    }
}
