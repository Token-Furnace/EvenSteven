package org.evensteven.phone.screening

/**
 * Pure JVM equivalent of the Android call-screening response flags
 * (`android.telecom.CallScreeningService.CallResponse`, mirrored by
 * `androidx.core.telecom.CallResponseCompat`).
 *
 * This module never references Android types: the platform screening service
 * translates one of these values into the real response builder. Each value
 * carries exactly the five flags the platform response exposes.
 *
 * Mapping from [ScreeningOutcome] (see [ScreeningCallResponseMapper]):
 *
 * | Coordinator outcome            | respond | disallow | reject | silence | skip log | skip notification |
 * |--------------------------------|---------|----------|--------|---------|----------|-------------------|
 * | [ScreeningOutcome.Allow]       | yes     | no       | no     | no      | no       | no                |
 * | [ScreeningOutcome.Reject]      | yes     | yes      | yes    | no      | no       | no                |
 * | [ScreeningOutcome.SilentReject]| yes     | yes      | yes    | yes     | yes      | yes               |
 * | [ScreeningOutcome.NoResponse]  | no      | no       | no     | no      | no       | no                |
 * | `null` / unknown (fail open)   | yes     | no       | no     | no      | no       | no                |
 *
 * Rationale:
 * - [ALLOW] responds explicitly instead of staying silent so Telecom records a
 *   screening decision; every flag is false, so the call rings, is logged and
 *   is notified normally.
 * - [REJECT] blocks the call (`disallowCall` + `rejectCall`) but leaves the
 *   call log and notification to Telecom, so an explicitly denied caller stays
 *   auditable.
 * - [SILENT_REJECT] additionally silences the ringtone and suppresses the call
 *   log entry and the notification: nothing disturbs the user.
 * - [NO_RESPONSE] sends nothing at all; Telecom then proceeds with the call
 *   (the fail-open behaviour of [ScreeningOutcome.NoResponse]).
 */
enum class ScreeningCallResponse(
    val respond: Boolean,
    val disallowCall: Boolean,
    val rejectCall: Boolean,
    val silenceCall: Boolean,
    val skipCallLog: Boolean,
    val skipNotification: Boolean,
) {
    ALLOW(
        respond = true,
        disallowCall = false,
        rejectCall = false,
        silenceCall = false,
        skipCallLog = false,
        skipNotification = false,
    ),

    REJECT(
        respond = true,
        disallowCall = true,
        rejectCall = true,
        silenceCall = false,
        skipCallLog = false,
        skipNotification = false,
    ),

    SILENT_REJECT(
        respond = true,
        disallowCall = true,
        rejectCall = true,
        silenceCall = true,
        skipCallLog = true,
        skipNotification = true,
    ),

    NO_RESPONSE(
        respond = false,
        disallowCall = false,
        rejectCall = false,
        silenceCall = false,
        skipCallLog = false,
        skipNotification = false,
    ),
}

/**
 * Deterministic, fail-open mapping from coordinator outcomes to response
 * flags.
 */
object ScreeningCallResponseMapper {

    /**
     * Returns the response flags for [outcome].
     *
     * A `null` (missing) or future/unknown outcome fails open to
     * [ScreeningCallResponse.ALLOW]; it never rejects, silences or skips.
     */
    fun map(outcome: ScreeningOutcome?): ScreeningCallResponse = when (outcome) {
        null -> ScreeningCallResponse.ALLOW
        ScreeningOutcome.Allow -> ScreeningCallResponse.ALLOW
        is ScreeningOutcome.Reject -> ScreeningCallResponse.REJECT
        is ScreeningOutcome.SilentReject -> ScreeningCallResponse.SILENT_REJECT
        ScreeningOutcome.NoResponse -> ScreeningCallResponse.NO_RESPONSE
        else -> ScreeningCallResponse.ALLOW
    }
}
