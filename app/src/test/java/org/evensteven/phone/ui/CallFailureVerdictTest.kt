package org.evensteven.phone.ui

import org.evensteven.phone.sip.CauseChain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * #833 review B1/B3 repair: [chainToFailureVerdict] composition pins.
 *
 * Main line = the network's reason exactly as received; when no reason
 * text was reported the code line itself is the main line and the small
 * line is blank (each code once, never an invented sentence). Small line
 * format: "SIP 503 · Q.850 34" (Q.850 only for a Q.850-protocol Reason,
 * RFC 3326 §2; RFC 3398 §7.2.4.1 mapping context, never derived).
 */
class CallFailureVerdictTest {

    @Test
    fun sipPhraseAndQ850_mainIsPhraseExactlyAsReceived_smallLineShowsBothCodes() {
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 3,
                telecomLabel = "SIP 503 · Q.850 34",
                telecomDescription = "Service Unavailable",
                telecomReason = "SIP 503 · Q.850 34",
                sipStatus = 503,
                sipReasonProtocol = "Q.850",
                sipReasonCause = 34,
                sipReasonText = "No Circuit Available",
            )
        )
        assertEquals("Service Unavailable", verdict.plainMessage)
        assertEquals("SIP 503 · Q.850 34", verdict.exactCode)
    }

    @Test
    fun sipCodeOnly_mainIsCodeLineExactlyAsReceived_smallLineBlankNoInventedSentence() {
        // telecomDisconnectText code-only shape: label == description == code line.
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 3,
                telecomLabel = "SIP 503 · Q.850 34",
                telecomDescription = "SIP 503 · Q.850 34",
                telecomReason = "SIP 503 · Q.850 34",
                sipStatus = 503,
                sipReasonProtocol = "Q.850",
                sipReasonCause = 34,
            )
        )
        assertEquals("SIP 503 · Q.850 34", verdict.plainMessage)
        assertEquals("", verdict.exactCode)
        assertFalse(verdict.plainMessage.contains("Call failed (code"))
    }

    @Test
    fun sipProtocolReasonCause_neverLabelledQ850() {
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 3,
                telecomLabel = "SIP 486",
                telecomDescription = "Busy Here",
                sipStatus = 486,
                sipReasonProtocol = "SIP",
                sipReasonCause = 486,
            )
        )
        assertEquals("Busy Here", verdict.plainMessage)
        assertEquals("SIP 486", verdict.exactCode)
    }

    @Test
    fun cellularLabel_mainIsOsLabelAsSupplied_smallLineIsTelecomConstant() {
        val verdict = chainToFailureVerdict(
            CauseChain(telecomCode = 5, telecomLabel = "Number unobtainable")
        )
        assertEquals("Number unobtainable", verdict.plainMessage)
        assertEquals("code 5", verdict.exactCode)
    }

    @Test
    fun cellularEmptyAndroidText_mainIsNetworkTextFromIms_androidTextStillWins() {
        val empty = CauseChain(telecomCode = 1, telecomLabel = "", telecomDescription = " ", imsExtraText = "Service Unavailable")
        assertEquals("Service Unavailable", chainToFailureVerdict(empty).plainMessage)
        assertEquals("code 1", chainToFailureVerdict(empty).exactCode)
        assertEquals("Line busy.", chainToFailureVerdict(empty.copy(telecomLabel = "Line busy.")).plainMessage)
    }

    @Test
    fun cellularCodeOnly_mainIsReportedConstantOnce_reasonNeverDisplayText() {
        // B3: DisconnectCause.reason is not-for-display/logging only, so a
        // reason-only end falls back to the constant itself, shown once.
        val verdict = chainToFailureVerdict(
            CauseChain(telecomCode = 9, telecomReason = "unassigned number")
        )
        assertEquals("code 9", verdict.plainMessage)
        assertEquals("", verdict.exactCode)
    }

    @Test
    fun noFinalTimeoutChain_mainIsNotProvisionalCodeOrInventedSentence() {
        // B3: provisionals are progress (RFC 3261 §21 1xx), never the
        // failure code; with sipStatus null the main line is the reported
        // telecom constant and the small line stays blank.
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 0,
                provisionalOnly = true,
                classKey = "noFinal-180ringing",
                lastProvisionalCodes = listOf(180),
                neverConnected = true,
            )
        )
        assertEquals("code 0", verdict.plainMessage)
        assertEquals("", verdict.exactCode)
        assertFalse(verdict.plainMessage.contains("180"))
        assertFalse(verdict.plainMessage.contains("Call failed (code"))
    }
}
