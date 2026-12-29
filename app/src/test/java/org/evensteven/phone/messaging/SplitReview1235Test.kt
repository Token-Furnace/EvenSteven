package org.evensteven.phone.messaging

import org.evensteven.phone.model.ProviderWords
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.ui.messages.ProviderDetailKind
import org.evensteven.phone.ui.messages.providerDetailKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Behavior regressions for offline SIP outcomes and provider words. */
class SplitReview1235Test {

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
            offlineAtHandoff = true,
            offlineNow = true,
        )
        assertEquals(VoipMessageStatus.FAILED, offline?.status)
        assertEquals(ProviderSendAttempts.OFFLINE_408, offline?.errorDetail)
        assertEquals(ProviderDetailKind.OFFLINE, providerDetailKind(offline?.errorDetail))
        assertTrue(offline?.errorDetail?.contains("408") == true)

        val online = SipMessageOutcomePolicy.decideOffline(
            VoipMessageStatus.SENDING,
            SipMessageOutcomePolicy.Outcome.Refused(timeout),
            offlineAtHandoff = true,
            offlineNow = false,
        )
        assertEquals(VoipMessageStatus.REJECTED, online?.status)
        assertEquals(timeout, online?.errorDetail)
    }

    @Test
    fun longTextOfflineZeroSentUsesOfflineDetailAndPartialStillShowsCount() {
        val zero = SipMessageOutcomePolicy.decidePieces(
            VoipMessageStatus.QUEUED,
            VoipMessageStatus.FAILED,
            "0 of 3 sent",
            offlineConfirmed = true,
            piecesSent = 0,
        )
        assertEquals(VoipMessageStatus.FAILED, zero?.status)
        assertEquals(ProviderSendAttempts.OFFLINE, zero?.errorDetail)

        val partial = SipMessageOutcomePolicy.decidePieces(
            VoipMessageStatus.SENDING,
            VoipMessageStatus.FAILED,
            "2 of 3 sent",
            offlineConfirmed = true,
            piecesSent = 2,
        )
        assertEquals("2 of 3 sent", partial?.errorDetail)
    }

    @Test
    fun offlineErrorDetailKeepsExistingOfflinePresentationCategory() {
        assertEquals(ProviderDetailKind.OFFLINE, providerDetailKind(ProviderSendAttempts.OFFLINE_408))
        assertEquals(ProviderDetailKind.OFFLINE, providerDetailKind(ProviderSendAttempts.OFFLINE))
    }
}
