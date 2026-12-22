package org.evensteven.phone.telecom

import org.evensteven.phone.screening.IncomingCall
import org.evensteven.phone.screening.ScreeningCallResponse
import org.evensteven.phone.screening.ScreeningCallResponseMapper
import org.evensteven.phone.screening.ScreeningOutcome

/**
 * Framework-free core of [ScreeningCallScreeningService.onScreenCall],
 * extracted so the exactly-once respond contract is observable in a JVM test.
 *
 * It reproduces the service flow exactly:
 * - [direction] OUTGOING returns without responding and without consulting
 *   the coordinator or any input (the service's API 29+ callDirection guard
 *   normally catches this first; this mirrors [decideCallScreening] as
 *   defense in depth);
 * - [direction] UNKNOWN fails open: one ALLOW response is built (inside the
 *   same catch-covered block as every other conversion) and sent at most
 *   once, without consulting the coordinator or any input thunk. An
 *   unattributable call is never screened (so never rejected) and Telecom
 *   does not wait out its screening timeout;
 * - [incomingCall] and [callerAvailability] are thunks so their framework
 *   reads stay under the same fail-open catch as the coordinator call;
 * - the [coordinator] outcome is mapped by [ScreeningCallResponseMapper] and
 *   fed to [decideCallScreening]; on INCOMING a NoResponse outcome (the
 *   coordinator's ineligible/role-not-held result, reached when Telecom
 *   binds the default dialer without the CALL_SCREENING role) fails open
 *   with exactly one ALLOW here, so Telecom does not wait out its 5s
 *   screening timeout (ring-wait fault). OUTGOING never reaches this far;
 * - [toResponse] converts to the platform response inside the catch-covered
 *   block: a throwing platform builder falls back to one ALLOW conversion
 *   attempt under the same catch, as before (a builder that throws again
 *   propagates without responding);
 * - [respond] is invoked at most once, only when a response exists, and
 *   outside the catch-covered block so a throwing platform respond is never
 *   retried into a second response.
 */
fun <R> screenAndRespondOnce(
    direction: CallScreeningDirection,
    callerAvailability: () -> CallerAvailability,
    incomingCall: () -> IncomingCall,
    coordinator: (IncomingCall) -> ScreeningOutcome,
    toResponse: (ScreeningCallResponse) -> R,
    respond: (R) -> Unit,
) {
    // Direction is the one input that always wins: a non-incoming call is
    // never answered here, so Telecom proceeds with default handling.
    if (direction == CallScreeningDirection.OUTGOING) return

    val response = try {
        if (direction == CallScreeningDirection.UNKNOWN) {
            // Unattributable direction: fail open with one explicit ALLOW
            // response. The coordinator and the input thunks are deliberately
            // not consulted, so no policy can reject a call we cannot attribute.
            toResponse(ScreeningCallResponse.ALLOW)
        } else {
            val action = ScreeningCallResponseMapper.map(coordinator(incomingCall()))
            val decision = decideCallScreening(
                direction = direction,
                callerAvailability = callerAvailability(),
                // Role-held snapshot is owned by the coordinator; the service
                // does not read RoleManager on this 5s path. The mapped action
                // already reflects the coordinator's role-gated outcome, so we
                // pass false as "not asserted by service" while keeping the input
                // explicit.
                roleHeld = false,
                screeningResponds = action.respond,
                screeningDisallows = action.disallowCall,
            )
            when (decision) {
                CallScreeningDecision.RESPOND_DISALLOW -> toResponse(action)
                // A responding ALLOW forwards the mapped action. A
                // non-responding action (NoResponse) reaching
                // RESPOND_ALLOW on INCOMING is converted to one explicit
                // ALLOW instead of sending the NO_RESPONSE flags / nothing:
                // the coordinator already gated eligibility, so when the
                // role IS held its Reject/SilentReject outcomes still take
                // the disallow branch above and are never bypassed here.
                CallScreeningDecision.RESPOND_ALLOW ->
                    toResponse(if (action.respond) action else ScreeningCallResponse.ALLOW)
                // Only OUTGOING decides delegate, and OUTGOING returned
                // above, so this is unreachable in this block; kept
                // exhaustive so a future delegate decision sends nothing.
                CallScreeningDecision.NO_RESPONSE_DELEGATE_TO_DEFAULT -> null
            }
        }
    } catch (_: Exception) {
        // Platform guidance: a screening service must always answer the
        // callback. Fail open with the default "allow" response - never
        // block a call because of a bad detail or a role that went away.
        toResponse(ScreeningCallResponse.ALLOW)
    }
    // Incoming NoResponse has been converted to an explicit ALLOW above;
    // a null here (delegate) is the outgoing-only path, which sends
    // nothing so Telecom proceeds with default handling.
    if (response != null) respond(response)
}
