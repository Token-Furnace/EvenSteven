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
 * | [ScreeningOutcome.Reject]      | yes     | yes      | yes    | yes     | no       | yes               |
 * | [ScreeningOutcome.SilentReject]| yes     | yes      | yes    | yes     | no       | yes               |
 * | [ScreeningOutcome.Apply] silent | yes    | no       | no     | yes     | no       | no                |
 * | [ScreeningOutcome.Apply] other | yes     | no       | no     | no      | no       | no                |
 * | [ScreeningOutcome.NoResponse]  | no      | no       | no     | no      | no       | no                |
 * | `null` / unknown (fail open)   | yes     | no       | no     | no      | no       | no                |
 *
 * Rationale (Steve's S25 blocked-call acceptance rule):
 * - Every blocked call must be **completely silent** (no ring, vibration,
 *   incoming UI, notification, missed-call alert or badge) **and** must keep a
 *   visible history entry with time and caller identity as presented (or a
 *   truthful withheld/unavailable label). So both blocking rows set
 *   `silenceCall` + `skipNotification`, and **no outcome ever sets
 *   `skipCallLog`**: a blocked call is never hidden from the call log/Recents
 *   and never presents as missed. [REJECT] and [SILENT_REJECT] therefore
 *   carry identical flags today; the two entries are kept because the
 *   coordinator outcomes they map from remain semantically distinct.
 * - [ALLOW] responds explicitly instead of staying silent so Telecom records a
 *   screening decision; every flag is false, so the call rings, is logged and
 *   is notified normally.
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

    /**
     * The phone does not ring, the caller hears normal ringing and voicemail works.
     * Android throws on `skipNotification` for a call that is not disallowed
     * ("Invalid response state for allowed call"), so that flag must stay false.
     */
    SILENCE(
        respond = true,
        disallowCall = false,
        rejectCall = false,
        silenceCall = true,
        skipCallLog = false,
        skipNotification = false,
    ),

    REJECT(
        respond = true,
        disallowCall = true,
        rejectCall = true,
        silenceCall = true,
        skipCallLog = false,
        skipNotification = true,
    ),

    SILENT_REJECT(
        respond = true,
        disallowCall = true,
        rejectCall = true,
        silenceCall = true,
        skipCallLog = false,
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
        is ScreeningOutcome.Apply ->
            if (outcome.action.isSilent) ScreeningCallResponse.SILENCE else ScreeningCallResponse.ALLOW
        is ScreeningOutcome.Reject -> ScreeningCallResponse.REJECT
        is ScreeningOutcome.SilentReject -> ScreeningCallResponse.SILENT_REJECT
        ScreeningOutcome.NoResponse -> ScreeningCallResponse.NO_RESPONSE
        else -> ScreeningCallResponse.ALLOW
    }
}
