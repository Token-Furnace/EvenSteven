package org.evensteven.phone.telecom

/**
 * Direction of the screened call as seen by the screening service.
 *
 * CallScreeningService.onScreenCall is invoked for incoming calls by platform
 * contract; OUTGOING is modeled so the decision surface delegates (never
 * responds) if a non-incoming call is ever delivered to the service. UNKNOWN
 * covers a missing or unrecognized platform direction (some OEMs report
 * `Call.Details.DIRECTION_UNKNOWN` on real incoming calls): it fails open with
 * one explicit ALLOW response instead of being screened as if it were
 * incoming, because an unattributable call must never be rejected.
 */
enum class CallScreeningDirection {
    INCOMING,
    OUTGOING,
    UNKNOWN,
}

/**
 * `android.telecom.Call.Details` callDirection values, mirrored here because
 * :telecom-sim is a plain JVM module that must not import Android types
 * (see scripts/check_telecom_sim.py). Verified against android-36 android.jar:
 * `DIRECTION_INCOMING = 0`, `DIRECTION_OUTGOING = 1`, `DIRECTION_UNKNOWN = -1`.
 */
object CallDirectionCode {
    const val INCOMING = 0
    const val OUTGOING = 1
    const val UNKNOWN = -1
}

/**
 * Pure mapping from a platform `Call.Details.callDirection` code to the
 * screening direction.
 *
 * Only the two known incoming/outgoing codes map to themselves; everything
 * else (DIRECTION_UNKNOWN and any future/unmapped value) maps to
 * [CallScreeningDirection.UNKNOWN] so the caller fails open rather than
 * treating an unattributable call as incoming.
 */
fun directionForCallDirection(code: Int): CallScreeningDirection = when (code) {
    CallDirectionCode.INCOMING -> CallScreeningDirection.INCOMING
    CallDirectionCode.OUTGOING -> CallScreeningDirection.OUTGOING
    else -> CallScreeningDirection.UNKNOWN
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
 * Direction is the one input that always wins, in this order:
 * - OUTGOING always delegates to default (no respondToCall): screening never
 *   answers a non-incoming call, so Telecom proceeds with default handling;
 * - UNKNOWN always responds ALLOW (fail open) before the mapped action is
 *   consulted: an unattributable call must not be rejected, and responding
 *   once avoids Telecom waiting out its screening timeout;
 * - if the mapped screening action says "do not respond" (coordinator
 *   NoResponse, e.g. the CALL_SCREENING role is not held), INCOMING now
 *   responds ALLOW (fail open): Telecom binds the default dialer's
 *   CallScreeningService regardless of that role, so sending nothing made
 *   Telecom wait out its 5000ms screening filter timeout before ringing
 *   (~5s late ring - ring-wait fault, cellular lane). This point is only
 *   reachable for INCOMING: OUTGOING and UNKNOWN are handled above;
 * - if the mapped screening action responds, allow unless it disallows.
 *
 * Caller availability and role-held snapshot are captured as decision inputs
 * but do not change the outcome at this site: the coordinator owns role and
 * policy and has already reflected them in the mapped screening action
 * ([screeningResponds]/[screeningDisallows]) passed in here. The function
 * remains pure so future policy slices can branch on these inputs without
 * touching service wiring.
 */
fun decideCallScreening(
    direction: CallScreeningDirection,
    callerAvailability: CallerAvailability,
    roleHeld: Boolean,
    screeningResponds: Boolean,
    screeningDisallows: Boolean,
): CallScreeningDecision {
    // Direction outranks everything the mapped action says.
    return when {
        direction == CallScreeningDirection.OUTGOING ->
            CallScreeningDecision.NO_RESPONSE_DELEGATE_TO_DEFAULT
        direction == CallScreeningDirection.UNKNOWN ->
            CallScreeningDecision.RESPOND_ALLOW
        // Only INCOMING reaches here (OUTGOING/UNKNOWN handled above):
        // fail open with a prompt ALLOW instead of silence. A coordinator
        // NoResponse here means ineligible/role-not-held (the #35 gates in
        // ScreeningCoordinator already ran and produced no deny outcome),
        // and Telecom - which bound us as default dialer - would otherwise
        // wait out its 5s screening timeout before ringing.
        !screeningResponds -> CallScreeningDecision.RESPOND_ALLOW
        screeningDisallows -> CallScreeningDecision.RESPOND_DISALLOW
        else -> CallScreeningDecision.RESPOND_ALLOW
    }
}
