package org.evensteven.phone.ui

import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.sip.CauseChain
import org.evensteven.phone.sip.isFailureClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #833 90s no-answer (Shri 27 Dec): focused presentation proofs. */
class NoAnswer90sPresentationTest {
    private val words = CallFailureDisplay.Words("Call not connected", "Call declined", "Number not found", "The line is busy")
    private val appEndedLine = "EvenSteven ended the call after 90 seconds of ringing."

    @Test
    fun appEndedUnansweredInternetCall_showsNoAnswerNoSmallLineAndMoreInfoLine() {
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 2,
                telecomLabel = "SIP 487",
                lastProvisionalCodes = listOf(180),
                neverConnected = true,
                farSideRang = true,
                appEndedRingingLimit = true,
            ), words, appEndedLine,
        )
        assertEquals("No answer", verdict.plainMessage)
        assertEquals("", verdict.exactCode)
        assertTrue("More info line present", verdict.details.contains(appEndedLine))
        assertTrue(verdict.hasMoreInfo)
    }

    @Test
    fun appEndedNoSipCode_inventedCodesNeverShown() {
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 2,
                lastProvisionalCodes = listOf(180),
                neverConnected = true,
                farSideRang = true,
                appEndedRingingLimit = true,
                sipStatus = 487,
            ), words, appEndedLine,
        )
        assertEquals("No answer", verdict.plainMessage)
        // 487 is our own CANCEL echo: never invented as 408/480, no small line.
        assertEquals("", verdict.exactCode)
        assertTrue(verdict.details.contains(appEndedLine))
    }

    @Test
    fun networkEndsFirst_noAnswerWithCodeReceived_withoutAppEndedLine() {
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 0,
                sipStatus = 480,
                telecomDescription = "Temporarily Unavailable",
                lastProvisionalCodes = listOf(180),
                waitDurationMs = 5_000,
                neverConnected = true,
                farSideRang = true,
            ), words, appEndedLine,
        )
        assertEquals("No answer", verdict.plainMessage)
        assertEquals("SIP 480", verdict.exactCode)
        assertFalse("network-ends-first never gets the app-ended line", verdict.details.contains(appEndedLine))
    }

    @Test
    fun answeredCall_neverCut_noFailureMessage() {
        val chain = CauseChain(
            telecomCode = 3,
            neverConnected = false,
            farSideRang = true,
            appEndedRingingLimit = false,
        )
        assertFalse(isFailureClass(chain))
        val verdict = chainToFailureVerdict(chain, words, appEndedLine)
        assertFalse(verdict.details.contains(appEndedLine))
    }

    @Test
    fun appEndedUnansweredInternetCall_isFailureClass_despiteOwnLocalHangup() {
        assertTrue(
            isFailureClass(
                CauseChain(
                    telecomCode = 2,
                    lastProvisionalCodes = listOf(180),
                    neverConnected = true,
                    farSideRang = true,
                    appEndedRingingLimit = true,
                )
            )
        )
    }

    @Test
    fun userTapEndWhileRinging_staysSilent() {
        assertFalse(
            isFailureClass(
                CauseChain(
                    telecomCode = 2,
                    lastProvisionalCodes = listOf(180),
                    neverConnected = true,
                    farSideRang = true,
                )
            )
        )
        assertFalse(
            isFailureClass(
                CauseChain(
                    telecomCode = 2,
                    lastProvisionalCodes = listOf(180),
                    neverConnected = true,
                    farSideRang = true,
                    appEndedRingingLimit = false,
                )
            )
        )
    }
}
