package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests for the pure, Android-free [CallFailureDisplay] verbatim helper
 * (#833 Steve ruling: verbatim-first, never empty, no invented wording).
 */
class CallFailureDisplayTest {

    @Test
    fun sipCodeAndPhrase_renderedExactlyAsReceived() {
        assertEquals(
            "486 Busy Here",
            CallFailureDisplay.verbatimRowText(
                CallFailureFields(sipStatus = 486, sipPhrase = "Busy Here"),
                CallTransportType.SIP
            )
        )
    }

    @Test
    fun sipReasonHeader_appendsLabelledQ850Cause() {
        assertEquals(
            "486 Busy Here Reason Q.850 cause=34 \"No Circuit Available\"",
            CallFailureDisplay.verbatimRowText(
                CallFailureFields(
                    sipStatus = 486, sipPhrase = "Busy Here",
                    sipReasonProtocol = "Q.850", sipReasonCause = 34, sipReasonText = "No Circuit Available"
                ),
                CallTransportType.SIP
            )
        )
    }

    @Test
    fun sipBareCodePhraseOnlyAndNullNeverEmpty() {
        assertEquals("486", CallFailureDisplay.verbatimRowText(CallFailureFields(sipStatus = 486), CallTransportType.SIP))
        assertEquals("Busy Here", CallFailureDisplay.verbatimRowText(CallFailureFields(sipPhrase = "Busy Here"), CallTransportType.SIP))
        // B3: no invented sentence - the reported constant itself.
        assertEquals("code 0", CallFailureDisplay.verbatimRowText(null, CallTransportType.SIP))
        assertEquals("code 3", CallFailureDisplay.verbatimRowText(CallFailureFields(telecomCode = 3), CallTransportType.SIP))
    }

    @Test
    fun cellularOsLocalizedLabelDescriptionThenCodeFallback_reasonNeverDisplayText() {
        assertEquals("Number unobtainable",
            CallFailureDisplay.verbatimRowText(CallFailureFields(telecomLabel = "Number unobtainable"), CallTransportType.CELLULAR))
        assertEquals("user busy",
            CallFailureDisplay.verbatimRowText(CallFailureFields(telecomDescription = "user busy"), CallTransportType.CELLULAR))
        // DisconnectCause.reason is not-for-display (logging only): with only
        // a reason reported, the fallback is the reported constant, and the
        // reason text must not surface (B3).
        assertEquals("code 0",
            CallFailureDisplay.verbatimRowText(CallFailureFields(telecomReason = "unassigned number"), CallTransportType.CELLULAR))
        assertEquals("code 5",
            CallFailureDisplay.verbatimRowText(CallFailureFields(telecomCode = 5), CallTransportType.CELLULAR))
    }

    @Test
    fun neverEmptyOverRepresentativeChainsIncludingNull() {
        val fields = CallFailureFields()
        assertNotNull(CallFailureDisplay.verbatimRowText(fields, CallTransportType.SIP))
        assertFalse(CallFailureDisplay.verbatimRowText(fields, CallTransportType.SIP).isBlank())
        assertFalse(CallFailureDisplay.verbatimRowText(fields, CallTransportType.CELLULAR).isBlank())

        for (transport in CallTransportType.entries) {
            assertFalse(
                "$transport blank",
                CallFailureDisplay.verbatimRowText(null, transport).isBlank()
            )
            assertFalse(
                "$transport all-blank fields blank",
                CallFailureDisplay.verbatimRowText(
                    CallFailureFields(telecomLabel = "", telecomDescription = "", telecomReason = "", sipPhrase = ""),
                    transport
                ).isBlank()
            )
        }
    }

    @Test
    fun callDirectionFailedRoundTrip() {
        assertEquals(CallDirection.FAILED, CallDirection.valueOf("FAILED"))
    }

    // ------------------------------------------------- reasonMain / codeLine (layout pair)

    @Test
    fun reasonMainSipPhraseExactlyAsReceived() {
        assertEquals(
            "Busy Here",
            CallFailureDisplay.reasonMain(
                CallFailureFields(sipStatus = 486, sipPhrase = "Busy Here"),
                CallTransportType.SIP
            )
        )
        // B3/m2: no phrase -> no main-line text; the bare code lives only on
        // the code line, so the code appears exactly once across the pair.
        assertNull(
            CallFailureDisplay.reasonMain(
                CallFailureFields(sipStatus = 486),
                CallTransportType.SIP
            )
        )
        assertNull(
            CallFailureDisplay.reasonMain(
                CallFailureFields(),
                CallTransportType.SIP
            )
        )
    }

    @Test
    fun codeLineSipStatusPlusQ850Cause() {
        assertEquals(
            "SIP 486",
            CallFailureDisplay.codeLine(
                CallFailureFields(sipStatus = 486),
                CallTransportType.SIP
            )
        )
        // Spec format (m1): "SIP 503 · Q.850 34" - the cause as received,
        // for a Q.850-protocol Reason (RFC 3326 §2), never derived (RFC 3398).
        assertEquals(
            "SIP 503 · Q.850 34",
            CallFailureDisplay.codeLine(
                CallFailureFields(sipStatus = 503, sipReasonProtocol = "Q.850", sipReasonCause = 34),
                CallTransportType.SIP
            )
        )
        // Legacy stored shape (cause without protocol) keeps Q.850 labelling.
        assertEquals(
            "SIP 503 · Q.850 34",
            CallFailureDisplay.codeLine(
                CallFailureFields(sipStatus = 503, sipReasonCause = 34),
                CallTransportType.SIP
            )
        )
        // m2: a SIP-protocol Reason cause is a SIP code, never a bogus Q.850.
        assertEquals(
            "SIP 503",
            CallFailureDisplay.codeLine(
                CallFailureFields(sipStatus = 503, sipReasonProtocol = "SIP", sipReasonCause = 486),
                CallTransportType.SIP
            )
        )
        assertNull(
            CallFailureDisplay.codeLine(
                CallFailureFields(sipPhrase = "Busy Here"),
                CallTransportType.SIP
            )
        )
        // m3: neither status nor phrase -> the reported constant, never empty.
        assertEquals(
            "code 0",
            CallFailureDisplay.codeLine(CallFailureFields(), CallTransportType.SIP)
        )
        assertNull(CallFailureDisplay.codeLine(null, CallTransportType.SIP))
    }

    @Test
    fun reasonMainCellularOsLabelThenDescriptionThenReason() {
        assertEquals("Number unobtainable",
            CallFailureDisplay.reasonMain(CallFailureFields(telecomLabel = "Number unobtainable"), CallTransportType.CELLULAR))
        assertEquals("user busy",
            CallFailureDisplay.reasonMain(CallFailureFields(telecomDescription = "user busy"), CallTransportType.CELLULAR))
        // reason is not-for-display/logging only: never the main line (B3).
        assertNull(
            CallFailureDisplay.reasonMain(CallFailureFields(telecomReason = "unassigned number"), CallTransportType.CELLULAR))
        assertNull(
            CallFailureDisplay.reasonMain(CallFailureFields(telecomCode = 5), CallTransportType.CELLULAR))
    }

    @Test
    fun cellularEmptyAndroidTextFallsBackToImsNetworkText() {
        val fields = CallFailureFields(telecomCode = 1, telecomLabel = "", imsExtraText = "Service Unavailable")
        assertEquals("Service Unavailable", CallFailureDisplay.reasonMain(fields, CallTransportType.CELLULAR))
        assertEquals("Service Unavailable", CallFailureDisplay.verbatimRowText(fields, CallTransportType.CELLULAR))
    }

    @Test
    fun codeLineCellularInterimCodeN() {
        assertEquals("code 5",
            CallFailureDisplay.codeLine(CallFailureFields(telecomCode = 5), CallTransportType.CELLULAR))
        assertEquals("code 0",
            CallFailureDisplay.codeLine(CallFailureFields(), CallTransportType.CELLULAR))
    }

    // ------------------------------------- vague list (Steve OK 13:59Z) pins

    private val words = CallFailureDisplay.Words("Call not connected", "Call declined", "Number not found", "The line is busy")

    @Test
    fun vague403_mainCallNotConnected_smallReportedTextPlusCode() {
        val fields = CallFailureFields(sipStatus = 403, sipPhrase = "Forbidden")
        assertEquals("Call not connected", CallFailureDisplay.lines(fields, CallTransportType.SIP, words).main)
        assertEquals("Forbidden · SIP 403", CallFailureDisplay.lines(fields, CallTransportType.SIP, words).small)
    }

    @Test
    fun vagueNoReason_mainCallNotConnected_codesOnlySmall() {
        val fields = CallFailureFields(telecomCode = 7)
        assertEquals("Call not connected", CallFailureDisplay.lines(fields, CallTransportType.CELLULAR, words).main)
        assertEquals("code 7", CallFailureDisplay.lines(fields, CallTransportType.CELLULAR, words).small)
    }

    private fun lines(transport: CallTransportType, fields: CallFailureFields) =
        CallFailureDisplay.lines(fields, transport, words).let { it.main to it.small }

    @Test
    fun sip404_reportedTextUnderneath_numberNotFoundOnlyWhenCertain() {
        val sip404 = CallFailureFields(sipStatus = 404, sipPhrase = "Not Found")
        assertEquals("Call not connected" to "Not Found · SIP 404", lines(CallTransportType.SIP, sip404))
        assertEquals("Call not connected" to "Number not found · SIP 404 · Q.850 1",
            lines(CallTransportType.SIP, sip404.copy(sipReasonProtocol = "Q.850", sipReasonCause = 1)))
        assertEquals("Call not connected" to "Number not found · SIP 604",
            lines(CallTransportType.SIP, CallFailureFields(sipStatus = 604, sipPhrase = "Does Not Exist Anywhere")))
    }

    @Test
    fun declined_onSipAndSim() {
        assertEquals("Call declined" to "Decline · SIP 603",
            lines(CallTransportType.SIP, CallFailureFields(sipStatus = 603, sipPhrase = "Decline")))
        assertEquals("Call declined" to "Decline · SIP 603",
            lines(CallTransportType.CELLULAR, CallFailureFields(imsCode = 361, imsExtra = 603, imsExtraText = "Decline")))
    }

    @Test
    fun sim404_imsNotFound_vagueOnSimCalls() {
        val fields = CallFailureFields(imsCode = 333, telecomLabel = "Not Found", telecomCode = 5)
        assertEquals("Call not connected", CallFailureDisplay.lines(fields, CallTransportType.CELLULAR, words).main)
        assertEquals("Not Found · code 5", CallFailureDisplay.lines(fields, CallTransportType.CELLULAR, words).small)
    }

    @Test
    fun clear503_unchangedVerbatimMainCodeUnder() {
        val fields = CallFailureFields(
            sipStatus = 503, sipPhrase = "Service Unavailable",
            sipReasonProtocol = "Q.850", sipReasonCause = 34
        )
        assertEquals("Service Unavailable", CallFailureDisplay.lines(fields, CallTransportType.SIP, words).main)
        assertEquals("SIP 503 · Q.850 34", CallFailureDisplay.lines(fields, CallTransportType.SIP, words).small)
    }

    @Test
    fun sip486_mainIsTheLineIs_busySmallLineSip486() {
        // 486 Busy: main is "The line is busy", small is "SIP 486".
        val fields = CallFailureFields(sipStatus = 486, sipPhrase = "Busy Here")
        assertEquals("The line is busy", CallFailureDisplay.lines(fields, CallTransportType.SIP, words).main)
        assertEquals("SIP 486", CallFailureDisplay.lines(fields, CallTransportType.SIP, words).small)
    }

    @Test
    fun sip486NoPhrase_mainIsCallNotConnected_smallSip486Once() {
        // 486 with no phrase: bare code, no reason text (Shri correction):
        // the vague main line "Call not connected" with the code line only.
        val fields = CallFailureFields(sipStatus = 486)
        assertEquals("Call not connected", CallFailureDisplay.lines(fields, CallTransportType.SIP, words).main)
        assertEquals("SIP 486", CallFailureDisplay.lines(fields, CallTransportType.SIP, words).small)
    }

    @Test
    fun simRow_showsTheNetworksSipCode_likeTheDialog() {
        val fields = CallFailureFields(
            telecomCode = 1, telecomLabel = "Number not valid", imsCode = 1515, imsExtra = 404,
        )
        assertEquals("Number not valid · SIP 404", CallFailureDisplay.lines(fields, CallTransportType.CELLULAR, words).small)
        assertEquals("SIP 500", CallFailureDisplay.codeLine(
            fields.copy(imsCode = 351, imsExtra = 500), CallTransportType.CELLULAR))
        assertEquals("code 1", CallFailureDisplay.codeLine(
            fields.copy(imsCode = 510, imsExtra = 404), CallTransportType.CELLULAR))
    }
}
