package org.evensteven.phone.ui

import org.evensteven.phone.calls.FailureVerdict
import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.sip.CauseChain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #833 repair (job 400 L1, board 179b7e9f): the failure dialog's "More info"
 * must show the app's own facts (line, server, time, connection, each only
 * when known) AND the approved app-ended line exactly once, only on the
 * watchdog case - the app itself ended the unanswered internet call at its
 * 90 s ringing limit. Network-ends-first keeps the code received WITHOUT the
 * app-ended More info line (Shri 8133079551).
 *
 * These tests exercise the ACTUAL assembled details list the dialog renders
 * ([assembleMoreInfoDetails] over verdicts from [chainToFailureVerdict]),
 * including the negative early remote end control: the remote end ends the
 * call early, before any watchdog, and the approved line stays out.
 */
class NoAnswer90sMoreInfoAssemblyTest {
    private val words = CallFailureDisplay.Words("Call not connected", "Call declined", "Number not found", "The line is busy")
    private val appEndedLine = "EvenSteven ended the call after 90 seconds of ringing."
    private val facts = listOf(
        "Line: s833-90s",
        "Server: 10.0.2.2:15060",
        "Time: 4:31 AM",
        "Connection: Wi-Fi · UDP",
    )

    private fun assembled(verdict: FailureVerdict): List<String> =
        assembleMoreInfoDetails(facts = facts, verdict = verdict, appEndedRingingLine = appEndedLine)

    @Test
    fun watchdogAppEnded_assembledKeepsFactsThenApprovedLineExactlyOnce() {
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
        val details = assembled(verdict)
        assertEquals("facts first, approved line last", facts + listOf(appEndedLine), details)
        assertEquals("approved line exactly once", 1, details.count { it == appEndedLine })
        assertTrue(verdict.hasMoreInfo)
    }

    @Test
    fun watchdogAppEndedWithoutSipCode_stillCarriesTheApprovedLineOnce() {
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
        assertEquals("", verdict.exactCode)
        val details = assembled(verdict)
        assertEquals(facts + listOf(appEndedLine), details)
        assertEquals("approved line exactly once", 1, details.count { it == appEndedLine })
    }

    @Test
    fun networkEndsFirstEarlyRemoteEnd_keepsReceivedCodeWithoutAppEndedLine() {
        // The remote ends it early (480 received long before any 90 s watchdog):
        // "No answer" with the code received, WITHOUT the app-ended line.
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
        val details = assembled(verdict)
        assertEquals("facts only, no app-ended line", facts, details)
        assertFalse(details.contains(appEndedLine))
    }

    @Test
    fun earlyRemoteEndBusy486_negativeControl_keepsCodeWithoutAppEndedLine() {
        // Negative control: the remote end ends early with 486 Busy Here; the
        // watchdog never fired, so the approved line must stay out entirely.
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 3,
                telecomLabel = "SIP 486",
                telecomDescription = "Busy Here",
                sipStatus = 486,
                lastProvisionalCodes = listOf(180),
                waitDurationMs = 8_000,
                neverConnected = true,
                farSideRang = true,
            ), words, appEndedLine,
        )
        assertEquals("The line is busy", verdict.plainMessage)
        assertEquals("SIP 486", verdict.exactCode)
        val details = assembled(verdict)
        assertEquals("facts only, no app-ended line", facts, details)
        assertFalse(details.contains(appEndedLine))
    }

    @Test
    fun earlyRemoteEnd408_noAnswerWithCode_withoutAppEndedLine() {
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 0,
                sipStatus = 408,
                telecomDescription = "Request Timeout",
                lastProvisionalCodes = listOf(183),
                waitDurationMs = 8_000,
                neverConnected = true,
                farSideRang = true,
            ), words, appEndedLine,
        )
        assertEquals("No answer", verdict.plainMessage)
        assertEquals("SIP 408", verdict.exactCode)
        val details = assembled(verdict)
        assertEquals(facts, details)
        assertFalse(details.contains(appEndedLine))
    }

    @Test
    fun userTapEndWhileRinging_keepsTheLineOut() {
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 2,
                lastProvisionalCodes = listOf(180),
                neverConnected = true,
                farSideRang = true,
                appEndedRingingLimit = false,
            ), words, appEndedLine,
        )
        val details = assembled(verdict)
        assertEquals(facts, details)
        assertFalse(details.contains(appEndedLine))
    }

    @Test
    fun emptyFacts_watchdogStillCarriesApprovedLineOnce() {
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 2,
                lastProvisionalCodes = listOf(180),
                neverConnected = true,
                farSideRang = true,
                appEndedRingingLimit = true,
            ), words, appEndedLine,
        )
        val details = assembleMoreInfoDetails(facts = emptyList(), verdict = verdict, appEndedRingingLine = appEndedLine)
        assertEquals(listOf(appEndedLine), details)
        assertEquals(1, details.count { it == appEndedLine })
    }
}
