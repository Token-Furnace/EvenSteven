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
        assertEquals("Call failed (code 0)", CallFailureDisplay.verbatimRowText(null, CallTransportType.SIP))
    }

    @Test
    fun cellularOsLocalizedLabelDescriptionReasonThenCodeFallback() {
        assertEquals("Number unobtainable",
            CallFailureDisplay.verbatimRowText(CallFailureFields(telecomLabel = "Number unobtainable"), CallTransportType.CELLULAR))
        assertEquals("user busy",
            CallFailureDisplay.verbatimRowText(CallFailureFields(telecomDescription = "user busy"), CallTransportType.CELLULAR))
        assertEquals("unassigned number",
            CallFailureDisplay.verbatimRowText(CallFailureFields(telecomReason = "unassigned number"), CallTransportType.CELLULAR))
        assertEquals("Call failed (code 5)",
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
        assertEquals(
            "486",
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
        assertEquals(
            "SIP 503 Q.850 cause=34",
            CallFailureDisplay.codeLine(
                CallFailureFields(sipStatus = 503, sipReasonCause = 34),
                CallTransportType.SIP
            )
        )
        assertNull(
            CallFailureDisplay.codeLine(
                CallFailureFields(sipPhrase = "Busy Here"),
                CallTransportType.SIP
            )
        )
    }

    @Test
    fun reasonMainCellularOsLabelThenDescriptionThenReason() {
        assertEquals("Number unobtainable",
            CallFailureDisplay.reasonMain(CallFailureFields(telecomLabel = "Number unobtainable"), CallTransportType.CELLULAR))
        assertEquals("user busy",
            CallFailureDisplay.reasonMain(CallFailureFields(telecomDescription = "user busy"), CallTransportType.CELLULAR))
        assertEquals("unassigned number",
            CallFailureDisplay.reasonMain(CallFailureFields(telecomReason = "unassigned number"), CallTransportType.CELLULAR))
        assertNull(
            CallFailureDisplay.reasonMain(CallFailureFields(telecomCode = 5), CallTransportType.CELLULAR))
    }

    @Test
    fun codeLineCellularInterimCodeN() {
        assertEquals("code 5",
            CallFailureDisplay.codeLine(CallFailureFields(telecomCode = 5), CallTransportType.CELLULAR))
        assertEquals("code 0",
            CallFailureDisplay.codeLine(CallFailureFields(), CallTransportType.CELLULAR))
    }
}
