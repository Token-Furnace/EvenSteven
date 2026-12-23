package org.evensteven.phone.model

import org.evensteven.phone.R
import org.evensteven.phone.data.SystemCallLogMapper
import org.evensteven.phone.screening.CallerPresentation as ScreeningCallerPresentation
import org.evensteven.phone.screening.labelKey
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
            callerPresentationLabelRes(CallerPresentation.RESTRICTED.labelKey)
        )
        assertEquals(R.string.history_unknown, callerPresentationLabelRes(CallerPresentation.UNKNOWN.labelKey))
        assertEquals(
            R.string.caller_presentation_payphone,
            callerPresentationLabelRes(CallerPresentation.PAYPHONE.labelKey)
        )
        assertEquals(
            R.string.caller_presentation_unavailable,
            callerPresentationLabelRes(CallerPresentation.UNAVAILABLE.labelKey)
        )
        // An allowed caller has no presentation label.
        assertNull(CallerPresentation.ALLOWED.labelKey)
    }

    @Test
    fun screeningPresentationMapsWithheldAndUnavailableToTheirLabels() {
        assertEquals(
            R.string.caller_presentation_withheld,
            screeningCallerPresentationLabelRes(ScreeningCallerPresentation.WITHHELD.labelKey)
        )
        assertEquals(
            R.string.history_unknown,
            screeningCallerPresentationLabelRes(ScreeningCallerPresentation.UNKNOWN.labelKey)
        )
        assertEquals(
            R.string.caller_presentation_unavailable,
            screeningCallerPresentationLabelRes(ScreeningCallerPresentation.UNAVAILABLE.labelKey)
        )
        assertNull(ScreeningCallerPresentation.ALLOWED.labelKey)
    }

    @Test
    fun callLogPresentationIntsMapAndUnknownIntsInventNoLabel() {
        // CallLog.Calls.NUMBER_PRESENTATION ordering (differs from
        // TelecomManager: PAYPHONE=4, UNAVAILABLE=5).
        assertEquals(
            R.string.caller_presentation_private,
            callLogLabelRes(SystemCallLogMapper.Presentation.labelKey(SystemCallLogMapper.Presentation.RESTRICTED))
        )
        assertEquals(
            R.string.history_unknown,
            callLogLabelRes(SystemCallLogMapper.Presentation.labelKey(SystemCallLogMapper.Presentation.UNKNOWN))
        )
        assertEquals(
            R.string.caller_presentation_payphone,
            callLogLabelRes(SystemCallLogMapper.Presentation.labelKey(SystemCallLogMapper.Presentation.PAYPHONE))
        )
        assertEquals(
            R.string.caller_presentation_unavailable,
            callLogLabelRes(SystemCallLogMapper.Presentation.labelKey(SystemCallLogMapper.Presentation.UNAVAILABLE))
        )
        assertNull(callLogLabelRes(SystemCallLogMapper.Presentation.labelKey(SystemCallLogMapper.Presentation.ALLOWED)))
        // Future/unknown provider ints never invent a label.
        assertNull(SystemCallLogMapper.Presentation.labelKey(0))
        assertNull(SystemCallLogMapper.Presentation.labelKey(-1))
        assertNull(SystemCallLogMapper.Presentation.labelKey(99))
        // No key means no label through the resolver either.
        assertNull(callLogLabelRes(null))
    }

    @Test
    fun vocabulariesAgreeWhereTheyOverlap() {
        // The call-log RESTRICTED int must agree with the core-model enum,
        // and UNKNOWN/UNAVAILABLE must agree across all three vocabularies.
        // (Screening names the restricted concept WITHHELD; that word order
        // difference is deliberate and pinned by the two tests above.)
        assertEquals(
            callerPresentationLabelRes(CallerPresentation.RESTRICTED.labelKey),
            callLogLabelRes(SystemCallLogMapper.Presentation.labelKey(SystemCallLogMapper.Presentation.RESTRICTED))
        )
        assertEquals(
            callerPresentationLabelRes(CallerPresentation.UNKNOWN.labelKey),
            callLogLabelRes(SystemCallLogMapper.Presentation.labelKey(SystemCallLogMapper.Presentation.UNKNOWN))
        )
        assertEquals(
            callerPresentationLabelRes(CallerPresentation.PAYPHONE.labelKey),
            callLogLabelRes(SystemCallLogMapper.Presentation.labelKey(SystemCallLogMapper.Presentation.PAYPHONE))
        )
        assertEquals(
            callerPresentationLabelRes(CallerPresentation.UNAVAILABLE.labelKey),
            callLogLabelRes(SystemCallLogMapper.Presentation.labelKey(SystemCallLogMapper.Presentation.UNAVAILABLE))
        )
        assertEquals(
            callerPresentationLabelRes(CallerPresentation.UNKNOWN.labelKey),
            screeningCallerPresentationLabelRes(ScreeningCallerPresentation.UNKNOWN.labelKey)
        )
        assertEquals(
            callerPresentationLabelRes(CallerPresentation.UNAVAILABLE.labelKey),
            screeningCallerPresentationLabelRes(ScreeningCallerPresentation.UNAVAILABLE.labelKey)
        )
    }
}
