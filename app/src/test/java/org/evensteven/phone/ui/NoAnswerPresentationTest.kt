package org.evensteven.phone.ui

import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.sip.CauseChain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Draft #833 presentation regressions. Lead should move/adapt into app/src/test. */
class NoAnswerPresentationTest {
    private val words = CallFailureDisplay.Words("Call not connected", "Call declined", "Number not found")

    @Test
    fun noAnswerAndLocalNetworkLoss_arePresentedFromRecordedEvidence() {
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 0,
                sipStatus = 480,
                telecomDescription = "Temporarily Unavailable",
                lastProvisionalCodes = listOf(180),
                waitDurationMs = 120_000,
                neverConnected = true,
            ), words,
        )
        assertEquals("No answer", verdict.plainMessage)
        assertEquals("SIP 480", verdict.exactCode)
        assertEquals("Temporarily Unavailable", verdict.serverSaid)

        val withRecordedStatus = chainToFailureVerdict(
            CauseChain(telecomCode = 1, telecomDescription = "I/O error", sipStatus = 503), words,
        )
        assertEquals("Call not connected. This phone lost its network connection.", withRecordedStatus.plainMessage)
        assertEquals("SIP 503", withRecordedStatus.exactCode)
        assertEquals(listOf("Reported by the app: I/O error"), withRecordedStatus.details)
        assertEquals(null, withRecordedStatus.serverSaid)

        val withoutStatus = chainToFailureVerdict(
            CauseChain(telecomCode = 1, telecomDescription = "I/O error"), words,
        )
        assertEquals("", withoutStatus.exactCode)
        assertTrue(withoutStatus.details.contains("Reported by the app: I/O error"))
    }
}
