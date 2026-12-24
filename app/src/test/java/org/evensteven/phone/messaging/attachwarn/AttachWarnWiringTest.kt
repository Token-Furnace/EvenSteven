package org.evensteven.phone.messaging.attachwarn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PROVIDER-REJECT slice D trigger precision source pins (#757 TRIGGER PRECISION + TIER CORRECTION):
 * popups fire ONLY at the provider attach pick result callback (never at send time), the carrier
 * attach pick stays send-time-only (no rows today; gap noted), the support action hosts the
 * consolidated provider-issue sheet, don't-warn-again persists unreliable only and never suppresses fails, and both
 * tier dialogs label every button for TalkBack via string resources.
 */
class AttachWarnWiringTest {

    private fun src(rel: String): String {
        val f = listOf("src/main/java/org/evensteven/phone/$rel", "app/src/main/java/org/evensteven/phone/$rel")
            .first { File(it).exists() }
        return File(f).readText()
    }

    @Test
    fun providerAttachPickResult_runsWarnCheckBeforeSend() {
        val tab = src("ui/messages/MessagesTab.kt")
        val checkAt = tab.indexOf("warnEngine.check(lineAccount, accountId, picked")
        assertTrue("pick result must run the content-detect check", checkAt >= 0)
        val armAt = tab.indexOf("pendingSend = doSend")
        assertTrue(armAt > checkAt)
        val fireAt = tab.indexOf("pendingSend?.invoke()")
        assertTrue("the check runs before the send fires", fireAt > checkAt)
        assertTrue(tab.contains("app.callCoordinator.sendPictures("))
    }

    @Test
    fun popupOnlyAtPickResult_notAtSendTime() {
        val tab = src("ui/messages/MessagesTab.kt")
        val composer = tab.substring(tab.indexOf("MessageComposer(")).substringBefore("NewSipMessageDialog(")
        assertFalse("composer send path carries no warning", composer.contains("AttachWarn"))
        val pickRegion = tab.substring(tab.indexOf("val pick ="), tab.indexOf("val sendAttached"))
        assertTrue("pick result must run the content-detect check", pickRegion.contains("warnEngine.check(lineAccount, accountId, picked"))
        val sendRegion = tab.substring(tab.indexOf("val sendAttached"), tab.indexOf("warnDialog?.let"))
        assertFalse("send path carries no warning", sendRegion.contains("AttachWarn"))
        assertTrue(sendRegion.contains("CarrierSmsHistoryHolder.sendPicture("))
        assertFalse("carrier attach pick carries no warning wiring", sendRegion.substringBefore("} else {").contains("AttachWarn"))
    }

    @Test
    fun sendAnywayProceeds_cancelAborts() {
        val tab = src("ui/messages/MessagesTab.kt")
        assertTrue(tab.contains("onSendAnyway = {"))
        assertTrue(tab.contains("pendingSend?.invoke()"))
        assertTrue(tab.contains("warnDialog = null"))
    }

    @Test
    fun supportAction_hostsConsolidatedSheet() {
        val tab = src("ui/messages/MessagesTab.kt")
        val hits = tab.split("attachWarnIssue(").size - 1
        assertTrue("both tiers host the consolidated provider-issue sheet", hits >= 2)
        assertTrue(tab.contains("org.evensteven.phone.ui.components.ProviderIssueSheet("))
    }

    @Test
    fun talkBackLabels_bothTiers() {
        val dialogs = src("messaging/attachwarn/AttachWarnDialogs.kt")
        for (res in listOf("attachwarn_send_anyway", "attachwarn_cancel", "attachwarn_see_results",
                "attachwarn_copy_support", "attachwarn_dont_warn",
                "attachwarn_unreliable_title", "attachwarn_unreliable_body", "attachwarn_fails_title",
                "attachwarn_fails_body")) {
            assertTrue("dialog labels $res for TalkBack", dialogs.contains("R.string.$res"))
        }
    }

    @Test
    fun dontWarnAgain_persistUnreliableOnly() {
        val dialogs = src("messaging/attachwarn/AttachWarnDialogs.kt")
        val unreliable = dialogs.substringAfter("AttachWarnUnreliableDialog(").substringBefore("AttachWarnFailsDialog(")
        assertTrue(unreliable.contains("attachwarn_dont_warn"))
        val fails = dialogs.substringAfter("AttachWarnFailsDialog(")
        assertFalse("fails tier never offers the opt-out", fails.contains("attachwarn_dont_warn"))
        assertFalse("fails tier never persists an opt-out", fails.contains("setOptOut"))
        val tab = src("ui/messages/MessagesTab.kt")
        val failsBranch = tab.substringAfter("AttachWarnFailsDialog(").substringBefore("AttachWarnUnreliableDialog(")
        assertFalse("fails branch never persists an opt-out", failsBranch.contains("setOptOut"))
        val unreliableBranch = tab.substringAfter("AttachWarnUnreliableDialog(")
        assertTrue(unreliableBranch.contains("setOptOut"))
    }

    @Test
    fun resultsLink_anchorAudioSection() {
        val asset = listOf("src/main/assets/provider_results.json", "app/src/main/assets/provider_results.json")
            .first { File(it).exists() }.let(::File).readText()
        assertTrue(asset.contains("\"resultsPageAnchor\": \"audio\""))
        val page = listOf("../docs/provider-results/voipms.md", "docs/provider-results/voipms.md")
            .first { File(it).exists() }.let(::File).readText()
        assertTrue(page.contains("## Audio"))
    }

    @Test
    fun supportSheetHasNoBlankSections() {
        val row = AttachRow(
            id = "x", provider = "voip.ms", route = "token", attachmentType = "audio", tier = AttachTier.UNRELIABLE,
            attempts = 6, arrived = 3, statusesSeen = listOf("undelivered")
        )
        val state = AttachWarnDialogState(row, "voip.ms", "VoIP.ms", "audio/mpeg", 40_000, AttachResultsTable())
        val issue = attachWarnIssue(state, "message")
        assertEquals("voip.ms delivered 3 of 6 audio attachments in our tests.", issue.plainText)
        assertEquals(listOf("undelivered"), issue.exactWords)
        assertEquals("words", attachWarnIssue(state.copy(row = row.copy(plainText = "words")), "message").plainText)
    }
}
