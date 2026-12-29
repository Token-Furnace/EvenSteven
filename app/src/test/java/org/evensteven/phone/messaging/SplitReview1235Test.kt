package org.evensteven.phone.messaging

import java.io.File
import org.evensteven.phone.model.ProviderWords
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.ui.messages.ProviderDetailKind
import org.evensteven.phone.ui.messages.providerDetailKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Focused regression pins for the production offline SIP and provider-word paths. */
class SplitReview1235Test {

    private fun source(relative: String): String = listOf(
        File("src/main/java/$relative"),
        File("app/src/main/java/$relative"),
    ).first { it.exists() }.readText()

    @Test
    fun providerWordsCollapseAsciiAndC1Controls() {
        assertEquals("before after", ProviderWords.bound("before\u0001after"))
        assertEquals("before after", ProviderWords.bound("before\u0085after"))
        val asciiAndC1 = ProviderWords.bound("a\u007fb\u009fc")
        assertEquals("a b c", asciiAndC1)
        assertFalse(asciiAndC1.any { it.code in 0x7f..0x9f })
    }

    @Test
    fun offline408UsesExistingLocalizedCodePathAndOnlineIsNegativeControl() {
        val timeout = "SIP 408 Request Timeout"
        val offline = SipMessageOutcomePolicy.decideOffline(
            VoipMessageStatus.SENDING,
            SipMessageOutcomePolicy.Outcome.Refused(timeout),
            offlineConfirmed = true,
        )
        assertEquals(VoipMessageStatus.FAILED, offline?.status)
        assertEquals(ProviderSendAttempts.OFFLINE_408, offline?.errorDetail)
        assertEquals(ProviderDetailKind.OFFLINE, providerDetailKind(offline?.errorDetail))
        assertTrue(offline?.errorDetail?.contains("408") == true)

        val online = SipMessageOutcomePolicy.decideOffline(
            VoipMessageStatus.SENDING,
            SipMessageOutcomePolicy.Outcome.Refused(timeout),
            offlineConfirmed = false,
        )
        assertEquals(VoipMessageStatus.REJECTED, online?.status)
        assertEquals(timeout, online?.errorDetail)
    }

    @Test
    fun productionRepositoryUsesOfflinePolicyOnlyForSipRows() {
        val repository = source("org/evensteven/phone/messaging/VoipMessageRepository.kt")
        val start = repository.indexOf("private fun nextStatusUpdate(")
        assertTrue("production status mapper missing", start >= 0)
        val end = repository.indexOf("\n    /** Row write", start)
        assertTrue("production status mapper end missing", end > start)
        val mapper = repository.substring(start, end)
        val sipGate = mapper.indexOf("if (row.transport != VoipMessageTransport.SIP_SIMPLE)")
        val offlinePolicy = mapper.indexOf("SipMessageOutcomePolicy.decideOffline(")
        assertTrue("SIP guard must run before offline policy", sipGate >= 0 && offlinePolicy > sipGate)
        assertTrue("offline verdict must be checked at the persisted outcome seam", mapper.contains("offlineConfirmed = isOfflineConfirmed()"))
        assertTrue(repository.contains("private fun isOfflineConfirmed()"))
    }

    @Test
    fun existing408StringsAreReachableFromOfflineUiCategory() {
        val ui = source("org/evensteven/phone/ui/messages/MessagesConversation.kt")
        assertTrue(ui.contains("item.visibleErrorDetailKind == ProviderDetailKind.OFFLINE && detail.contains(\"408\")"))
        assertTrue(ui.contains("R.string.msg_err_offline_code"))
        assertTrue(ui.contains("R.string.msg_err_offline_408_meaning"))
    }
}
