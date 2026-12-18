package org.evensteven.phone.model

import androidx.annotation.StringRes
import org.evensteven.phone.R
import org.evensteven.phone.data.SystemCallLogMapper
import org.evensteven.phone.screening.CallerPresentation as ScreeningCallerPresentation

/**
 * App-side localized labels for the three caller-presentation vocabularies
 * (issue #29 AC2): the core-model [CallerPresentation] enum (SIM/cellular
 * call UI), the screening-core [ScreeningCallerPresentation] enum, and the
 * raw CallLog.Calls.NUMBER_PRESENTATION ints decoded by
 * [SystemCallLogMapper.Presentation] (call log).
 *
 * The mapping is deliberately null for ALLOWED and for unrecognized ints:
 * an allowed caller has no presentation label, and an unknown int must not
 * invent one (the row simply shows its populated name/number). The UNKNOWN
 * value reuses [R.string.history_unknown] so the generic fallback wording
 * lives in exactly one resource. Labels describe only what the carrier
 * reports — never verification or spam claims.
 */
@get:StringRes
val CallerPresentation.labelRes: Int?
    get() = when (this) {
        CallerPresentation.ALLOWED -> null
        CallerPresentation.RESTRICTED -> R.string.caller_presentation_private
        CallerPresentation.UNKNOWN -> R.string.history_unknown
        CallerPresentation.PAYPHONE -> R.string.caller_presentation_payphone
        CallerPresentation.UNAVAILABLE -> R.string.caller_presentation_unavailable
    }

/**
 * Screening vocabulary: WITHHELD is the screening name for a restricted
 * (withheld) caller; screening has no PAYPHONE value — Telecom payphone
 * maps to UNKNOWN there at the boundary.
 */
@get:StringRes
val ScreeningCallerPresentation.labelRes: Int?
    get() = when (this) {
        ScreeningCallerPresentation.ALLOWED -> null
        ScreeningCallerPresentation.WITHHELD -> R.string.caller_presentation_withheld
        ScreeningCallerPresentation.UNKNOWN -> R.string.history_unknown
        ScreeningCallerPresentation.UNAVAILABLE -> R.string.caller_presentation_unavailable
    }

/**
 * Call-log vocabulary: raw NUMBER_PRESENTATION ints. CallLog ordering
 * differs from TelecomManager (PAYPHONE=4, UNAVAILABLE=5 — see
 * [SystemCallLogMapper.Presentation]); unrecognized/future ints map to
 * null so no label is invented for them.
 */
@StringRes
fun callLogPresentationLabelRes(presentation: Int): Int? = when (presentation) {
    SystemCallLogMapper.Presentation.ALLOWED -> null
    SystemCallLogMapper.Presentation.RESTRICTED -> R.string.caller_presentation_private
    SystemCallLogMapper.Presentation.UNKNOWN -> R.string.history_unknown
    SystemCallLogMapper.Presentation.PAYPHONE -> R.string.caller_presentation_payphone
    SystemCallLogMapper.Presentation.UNAVAILABLE -> R.string.caller_presentation_unavailable
    else -> null
}
