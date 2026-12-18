package org.evensteven.phone.model

import org.evensteven.phone.R
import org.evensteven.phone.data.SystemCallLogMapper
import org.evensteven.phone.screening.CallerPresentation as ScreeningCallerPresentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Issue #29 AC2: every caller-presentation vocabulary maps to its localized
 * label resource; ALLOWED and unrecognized values map to null so no label
 * is invented; the vocabularies agree where they overlap. Pure JVM: R
 * fields are compile-time int constants, so no device or resource loading
 * is needed.
 */
class CallerPresentationLabelsTest {

    @Test
    fun coreModelPresentationMapsEveryValueToItsLabelResource() {
        assertEquals(
            R.string.caller_presentation_private,
            CallerPresentation.RESTRICTED.labelRes
        )
        assertEquals(R.string.history_unknown, CallerPresentation.UNKNOWN.labelRes)
        assertEquals(
            R.string.caller_presentation_payphone,
            CallerPresentation.PAYPHONE.labelRes
        )
        assertEquals(
            R.string.caller_presentation_unavailable,
            CallerPresentation.UNAVAILABLE.labelRes
        )
        // An allowed caller has no presentation label.
        assertNull(CallerPresentation.ALLOWED.labelRes)
    }

    @Test
    fun screeningPresentationMapsWithheldAndUnavailableToTheirLabels() {
        assertEquals(
            R.string.caller_presentation_withheld,
            ScreeningCallerPresentation.WITHHELD.labelRes
        )
        assertEquals(
            R.string.history_unknown,
            ScreeningCallerPresentation.UNKNOWN.labelRes
        )
        assertEquals(
            R.string.caller_presentation_unavailable,
            ScreeningCallerPresentation.UNAVAILABLE.labelRes
        )
        assertNull(ScreeningCallerPresentation.ALLOWED.labelRes)
    }

    @Test
    fun callLogPresentationIntsMapAndUnknownIntsInventNoLabel() {
        // CallLog.Calls.NUMBER_PRESENTATION ordering (differs from
        // TelecomManager: PAYPHONE=4, UNAVAILABLE=5).
        assertEquals(
            R.string.caller_presentation_private,
            callLogPresentationLabelRes(SystemCallLogMapper.Presentation.RESTRICTED)
        )
        assertEquals(
            R.string.history_unknown,
            callLogPresentationLabelRes(SystemCallLogMapper.Presentation.UNKNOWN)
        )
        assertEquals(
            R.string.caller_presentation_payphone,
            callLogPresentationLabelRes(SystemCallLogMapper.Presentation.PAYPHONE)
        )
        assertEquals(
            R.string.caller_presentation_unavailable,
            callLogPresentationLabelRes(SystemCallLogMapper.Presentation.UNAVAILABLE)
        )
        assertNull(callLogPresentationLabelRes(SystemCallLogMapper.Presentation.ALLOWED))
        // Future/unknown provider ints never invent a label.
        assertNull(callLogPresentationLabelRes(0))
        assertNull(callLogPresentationLabelRes(-1))
        assertNull(callLogPresentationLabelRes(99))
    }

    @Test
    fun vocabulariesAgreeWhereTheyOverlap() {
        // The call-log RESTRICTED int must agree with the core-model enum,
        // and UNKNOWN/UNAVAILABLE must agree across all three vocabularies.
        // (Screening names the restricted concept WITHHELD; that word order
        // difference is deliberate and pinned by the two tests above.)
        assertEquals(
            CallerPresentation.RESTRICTED.labelRes,
            callLogPresentationLabelRes(SystemCallLogMapper.Presentation.RESTRICTED)
        )
        assertEquals(
            CallerPresentation.UNKNOWN.labelRes,
            callLogPresentationLabelRes(SystemCallLogMapper.Presentation.UNKNOWN)
        )
        assertEquals(
            CallerPresentation.PAYPHONE.labelRes,
            callLogPresentationLabelRes(SystemCallLogMapper.Presentation.PAYPHONE)
        )
        assertEquals(
            CallerPresentation.UNAVAILABLE.labelRes,
            callLogPresentationLabelRes(SystemCallLogMapper.Presentation.UNAVAILABLE)
        )
        assertEquals(
            CallerPresentation.UNKNOWN.labelRes,
            ScreeningCallerPresentation.UNKNOWN.labelRes
        )
        assertEquals(
            CallerPresentation.UNAVAILABLE.labelRes,
            ScreeningCallerPresentation.UNAVAILABLE.labelRes
        )
    }
}
