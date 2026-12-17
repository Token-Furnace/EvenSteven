package org.evensteven.phone.telecom

/**
 * Direction of the screened call as seen by the screening service.
 *
 * CallScreeningService.onScreenCall is invoked for incoming calls by platform
 * contract; OUTGOING is modeled for completeness/testing of the decision surface.
 */
enum class CallScreeningDirection {
    INCOMING,
    OUTGOING,
}

/**
 * Caller availability as the service can observe from Call.Details.
 *
 * AVAILABLE means a scheme-specific number was present. UNAVAILABLE means the
 * handle/presentation is explicitly unavailable. UNKNOWN covers missing number,
 * unknown/restricted/payphone/unmapped presentations, or anything not clearly
 * available.
 */
enum class CallerAvailability {
    AVAILABLE,
    UNAVAILABLE,
    UNKNOWN,
}

/** Pure outcome for the screening service response decision. */
enum class CallScreeningDecision {
    RESPOND_ALLOW,
    RESPOND_DISALLOW,
    NO_RESPONSE_DELEGATE_TO_DEFAULT,
}

/**
 * Pure decision for the single screening-service respond site.
 *
 * Mirrors current packet behavior (allow-only pass-through, issue #35 slice B):
 * - if the mapped screening action says "do not respond", delegate to default
 *   (no respondToCall) so Telecom proceeds;
 * - if the mapped screening action responds, allow unless it disallows.
 *
 * Direction, caller availability, and role-held snapshot are captured as the
 * decision inputs requested by the slice; in the current packet behavior they
 * do not change the outcome because the service/coordinator path is allow-only
 * and does not branch on them at this site. The function remains pure so future
 * policy slices can branch on these inputs without touching service wiring.
 */
fun decideCallScreening(
    direction: CallScreeningDirection,
    callerAvailability: CallerAvailability,
    roleHeld: Boolean,
    screeningResponds: Boolean,
    screeningDisallows: Boolean,
): CallScreeningDecision {
    // Direction/caller/role are part of the decision surface but do not alter
    // the current allow-only packet behavior.
    return when {
        !screeningResponds -> CallScreeningDecision.NO_RESPONSE_DELEGATE_TO_DEFAULT
        screeningDisallows -> CallScreeningDecision.RESPOND_DISALLOW
        else -> CallScreeningDecision.RESPOND_ALLOW
    }
}
