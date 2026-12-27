package org.evensteven.phone.ui

import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.sip.CauseChain
import org.evensteven.phone.ui.components.callFailureLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #833 layout pins (Steve+Shri 21 Dec, Shri correction 13:32Z):
 * [chainToFailureVerdict] composition.
 *
 * Main line = the network's reason exactly as received; when no reason
 * text was reported the main line is "Call not connected" (vague/unknown,
 * replaces "Call failed") and the code line renders underneath it (each
 * code once, underneath the main line). Small line format:
 * "SIP 503 · Q.850 34" (Q.850 only for a Q.850-protocol Reason,
 * RFC 3326 §2; RFC 3398 §7.2.4.1 mapping context, never derived).
 */
class CallFailureVerdictTest {

    /** The app passes the translated text; the tests use the English one. */
    private val words = CallFailureDisplay.Words("Call not connected", "Call declined", "Number not found", "The line is busy")

    private fun chainToFailureVerdict(chain: CauseChain) = chainToFailureVerdict(chain, words)

    @Test
    fun sim404_unansweredOnS25_isVague_numberNotValidIsNeverTheMainLine() {
        // As received on 22 December 2026 for a number that rang and wasn't answered.
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 1,
                telecomLabel = "Number not valid",
                imsCode = 1515,
                imsExtra = 404,
                imsExtraText = "Not Found",
            )
        )
        assertEquals("Call not connected", verdict.plainMessage)
        assertEquals("Not Found · SIP 404", verdict.exactCode)
        // Android's text is one tap away, never left out.
        assertTrue(verdict.hasMoreInfo)
        assertEquals("Not Found" to "Number not valid", verdict.networkSaid to verdict.androidSaid)
    }

    @Test
    fun refusedVideoCall_saysSo_onlyForA488OnACallPlacedWithVideo() {
        fun lines(code: Int, text: String?, video: Boolean, short: Boolean = false): Pair<String, String> {
            val chain = CauseChain(telecomLabel = "SIP $code", telecomDescription = text, sipStatus = code)
            val v = chainToFailureVerdict(chain).withRefusedVideo(
                chain, video, short, "Video call not connected",
            ) { "Video call not connected. Server said: \"$it\"" }
            return v.plainMessage to v.exactCode
        }
        val said = "Not Acceptable Here"
        assertEquals("Video call not connected. Server said: \"$said\"" to "SIP 488", lines(488, said, video = true))
        // Toast and banner: a short main line, the server's words before the code.
        assertEquals("Video call not connected" to "$said · SIP 488", lines(488, said, video = true, short = true))
        assertEquals("Video call not connected" to "SIP 488", lines(488, null, video = true))
        // A voice call, or another reason, keeps its own message.
        assertEquals(said to "SIP 488", lines(488, said, video = false))
        assertEquals("Busy Here" to "SIP 486", lines(486, "Busy Here", video = true))
    }

    @Test
    fun simSmallLine_isTheNetworksSipCode_onlyWhenAndroidSaysItIsOne() {
        fun sim(label: String?, ims: Int?, extra: Int?) =
            chainToFailureVerdict(CauseChain(telecomCode = 1, telecomLabel = label, imsCode = ims, imsExtra = extra))
        // As received on the S25, 22 and 23 December 2026.
        assertEquals("Call not connected", sim("Call ended.", 332, 403).plainMessage)
        assertEquals("Call ended. · SIP 403", sim("Call ended.", 332, 403).exactCode)
        assertEquals("Line busy.", sim("Line busy.", 338, 486).plainMessage)
        assertEquals("SIP 486", sim("Line busy.", 338, 486).exactCode)
        // Not a SIP code: another IMS code, a success, or no extra code.
        assertEquals("code 1", sim("Call ended.", 510, 404).exactCode)
        assertEquals("code 1", sim("Call ended.", 338, 200).exactCode)
        assertEquals("code 1", sim("Call ended.", 338, null).exactCode)
        assertEquals("code 1", sim("Call ended.", null, 404).exactCode)
    }

    @Test
    fun missingReason_usesTheTranslatedText() {
        val verdict = chainToFailureVerdict(
            CauseChain(telecomCode = 1), words.copy(notConnected = "Anruf nicht verbunden")
        )
        assertEquals("Anruf nicht verbunden", verdict.plainMessage)
    }

    @Test
    fun lineForToastAndBanner_isTwoLines_andNeverCutsTheCode() {
        val busy = CauseChain(telecomCode = 7, telecomLabel = "SIP 486", telecomDescription = "Busy Here", sipStatus = 486)
        assertEquals("The line is busy\nSIP 486", callFailureLine(chainToFailureVerdict(busy)))
        val long = callFailureLine(chainToFailureVerdict(busy.copy(telecomDescription = "x".repeat(200))))
        assertEquals("x".repeat(39) + "…\nSIP 486", long)
    }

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
    fun sipCodeOnly_noReasonText_mainIsCallNotConnected_smallLineCodeUnderneath() {
        // telecomDisconnectText code-only shape: label == description == code line,
        // no reason text reported -> vague/unknown main line, code underneath.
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
        assertEquals("Call not connected", verdict.plainMessage)
        assertEquals("SIP 503 · Q.850 34", verdict.exactCode)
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
        assertEquals("The line is busy", verdict.plainMessage)
        assertEquals("SIP 486", verdict.exactCode)
        assertNull(verdict.networkSaid)
        assertNull(verdict.serverSaid)
        assertTrue(verdict.details.isNotEmpty())
    }

    @Test
    fun sip486_mainIsTheLineIs_busySmallLineSip486() {
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 3,
                telecomLabel = "SIP 486",
                telecomDescription = "Busy Here",
                sipStatus = 486,
            )
        )
        assertEquals("The line is busy", verdict.plainMessage)
        assertEquals("SIP 486", verdict.exactCode)
        assertNull(verdict.networkSaid)
        assertNull(verdict.serverSaid)
        assertTrue(verdict.details.isNotEmpty())
        assertEquals("The line is busy\nSIP 486", verdict.plainMessage + "\n" + verdict.exactCode)
    }

    @Test
    fun sip600_unchanged_mainIsPhrase_smallLineSip600() {
        assertEquals("Busy Everywhere" to "SIP 600", sip(600, "Busy Everywhere"))
    }

    @Test
    fun sip503_unchanged_mainIsPhrase_smallLineSip503() {
        assertEquals("Service Unavailable" to "SIP 503", sip(503, "Service Unavailable"))
    }

    private fun sip(status: Int, phrase: String?, q850: Int? = null) = chainToFailureVerdict(
        CauseChain(
            telecomCode = 3, telecomLabel = "SIP $status", telecomDescription = phrase, sipStatus = status,
            sipReasonProtocol = q850?.let { "Q.850" }, sipReasonCause = q850,
        )
    ).let { it.plainMessage to it.exactCode }

    @Test
    fun sip404_isNotCertain_mainCallNotConnected_reportedTextUnderneath() {
        // Shri, 24 December 2026: "Not Found" doesn't say what isn't found.
        assertEquals("Call not connected" to "Not Found · SIP 404", sip(404, "Not Found"))
    }

    @Test
    fun numberCertainlyNotFound_saysSoUnderneath() {
        assertEquals("Call not connected" to "Number not found · SIP 604", sip(604, "Does Not Exist Anywhere"))
        assertEquals("Call not connected" to "Number not found · SIP 410", sip(410, "Gone"))
        assertEquals("Call not connected" to "Number not found · SIP 404 · Q.850 1", sip(404, "Not Found", q850 = 1))
        // Q.850 3, no route: the number may well exist.
        assertEquals("Call not connected" to "Not Found · SIP 404 · Q.850 3", sip(404, "Not Found", q850 = 3))
    }

    @Test
    fun sip603_mainCallDeclined_reportedTextUnderneath() {
        assertEquals("Call declined" to "Decline · SIP 603", sip(603, "Decline"))
        assertEquals("Call declined" to "SIP 603", sip(603, null))
    }

    @Test
    fun sip403_vagueList_mainCallNotConnected_smallReportedTextPlusCode() {
        // Steve OK 13:59Z: 403 (SIP+SIM) is on the vague list -> main line
        // "Call not connected", small line reported text + code underneath
        // ('Forbidden · SIP 403'), no blocked/not-allowed wording.
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 3,
                telecomLabel = "SIP 403",
                telecomDescription = "Forbidden",
                sipStatus = 403,
            )
        )
        assertEquals("Call not connected", verdict.plainMessage)
        assertEquals("Forbidden · SIP 403", verdict.exactCode)
        assertFalse(verdict.plainMessage.contains("blocked"))
        assertFalse(verdict.plainMessage.contains("not allowed"))
    }

    @Test
    fun sim403_imsForbiddenCode_vagueList_mainCallNotConnected_smallReportedTextPlusCode() {
        // SIM 403: ImsReasonInfo CODE_SIP_FORBIDDEN 332 on the vague list.
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 5,
                telecomLabel = "Forbidden",
                imsCode = 332,
            )
        )
        assertEquals("Call not connected", verdict.plainMessage)
        assertEquals("Forbidden · code 5", verdict.exactCode)
    }

    @Test
    fun sim404_imsNotFoundCode_mainCallNotConnected() {
        // Steve OK 13:59Z: 404 -> vague; small line reported
        // text + code.
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 5,
                telecomLabel = "Not Found",
                imsCode = 333,
            )
        )
        assertEquals("Call not connected", verdict.plainMessage)
        assertEquals("Not Found · code 5", verdict.exactCode)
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
    fun sim_networkTextFirst_moreInfoOnlyWhenAndroidSaidSomethingElse() {
        val empty = CauseChain(telecomCode = 1, telecomLabel = "", telecomDescription = " ", imsExtraText = "Service Unavailable")
        assertEquals("Service Unavailable", chainToFailureVerdict(empty).plainMessage)
        assertEquals("code 1", chainToFailureVerdict(empty).exactCode)
        assertFalse(chainToFailureVerdict(empty).hasMoreInfo)
        val both = chainToFailureVerdict(empty.copy(telecomLabel = "Line busy.", imsExtraText = "Busy Here"))
        assertEquals("Busy Here", both.plainMessage)
        assertEquals("Line busy.", both.androidSaid)
        assertTrue(both.hasMoreInfo)
        val androidOnly = chainToFailureVerdict(CauseChain(telecomCode = 1, telecomLabel = "Line busy."))
        assertEquals("Line busy.", androidOnly.plainMessage)
        assertFalse(androidOnly.hasMoreInfo)
    }

    @Test
    fun sipServersOwnWords_areOneTapAway_whenOursReplaceThem() {
        fun verdict(status: Int, phrase: String) = chainToFailureVerdict(
            CauseChain(telecomCode = 3, telecomLabel = "SIP $status", telecomDescription = phrase, sipStatus = status))
        assertEquals("Does Not Exist Anywhere", verdict(604, "Does Not Exist Anywhere").serverSaid)
        assertEquals(null, verdict(604, "Does Not Exist Anywhere").networkSaid)
        assertTrue(verdict(604, "Does Not Exist Anywhere").hasMoreInfo)
        for ((status, phrase) in listOf(486 to "Busy Here", 603 to "Decline", 404 to "Not Found")) {
            assertFalse(phrase, verdict(status, phrase).hasMoreInfo)
            assertEquals(null, verdict(status, phrase).androidSaid)
            // The app's own facts are more to show too.
            assertTrue(phrase, verdict(status, phrase).copy(details = listOf("Line: Office")).hasMoreInfo)
        }
    }

    @Test
    fun cellularCodeOnly_noReasonText_mainIsCallNotConnected_codeUnderneath() {
        // Shri correction 13:32Z: DisconnectCause.reason is not-for-display/
        // logging only, so a reason-only end reports no reason text -> the
        // vague/unknown main line "Call not connected" with the code under it.
        val verdict = chainToFailureVerdict(
            CauseChain(telecomCode = 9, telecomReason = "unassigned number")
        )
        assertEquals("Call not connected", verdict.plainMessage)
        assertEquals("code 9", verdict.exactCode)
    }

    @Test
    fun noFinalTimeoutChain_mainIsCallNotConnected_codeUnderneath() {
        // provisionals are progress (RFC 3261 §21 1xx), never the failure
        // code; no reason text -> "Call not connected" main line with the
        // reported telecom constant underneath, 180 never on the main line.
        val verdict = chainToFailureVerdict(
            CauseChain(
                telecomCode = 0,
                provisionalOnly = true,
                classKey = "noFinal-180ringing",
                lastProvisionalCodes = listOf(180),
                neverConnected = true,
            )
        )
        assertEquals("Call not connected", verdict.plainMessage)
        assertEquals("code 0", verdict.exactCode)
        assertFalse(verdict.plainMessage.contains("180"))
        assertFalse(verdict.plainMessage.contains("Call failed (code"))
    }
}
