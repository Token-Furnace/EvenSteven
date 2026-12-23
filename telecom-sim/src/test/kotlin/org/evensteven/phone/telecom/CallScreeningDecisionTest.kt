package org.evensteven.phone.telecom

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Matrix over (direction x caller availability x role held) for the pure
 * screening-service response decision.
 *
 * Current packet behavior (ScreeningCallScreeningService.onScreenCall):
 * - the service maps the coordinator outcome to a platform CallResponse and
 *   responds when action.respond is true. Ring-wait fix (cellular lane):
 *   for INCOMING calls a no-response mapped action now decides
 *   RESPOND_ALLOW (screenAndRespondOnce converts it to one explicit ALLOW),
 *   because Telecom binds the default dialer's screening service regardless
 *   of the CALL_SCREENING role and sending nothing made it wait out its 5s
 *   filter timeout (~5s late ring). OUTGOING still delegates with no
 *   response (screening never answers outgoing calls).
 * - on exception it fails open with allowCallResponse() (not modeled here;
 *   that is the service catch path, not the pure decision).
 * - onScreenCall is only invoked for incoming calls by platform contract, so
 *   OUTGOING is not observed in production; it is included in the matrix to
 *   pin the direction guard instead: OUTGOING always delegates to default
 *   (no response), whatever the mapped action says, mirroring the service's
 *   API 29+ callDirection early return.
 * - UNKNOWN (Call.Details.DIRECTION_UNKNOWN, reported by some OEMs on real
 *   incoming calls) always responds ALLOW before the mapped action is
 *   consulted: unattributable calls fail open and are never rejected.
 * - caller availability and role-held snapshot do not branch in the service's
 *   current respond decision (coordinator owns role/policy); the matrix pins
 *   that they do not alter the outcome.
 *
 * The disallow case is included because the service code structurally supports
 * it (it forwards action.toPlatformCallResponse() for any responding action),
 * even though the current allow-only posture means the coordinator does not
 * produce it today.
 */
class CallScreeningDecisionTest {

    private val availabilities = CallerAvailability.values().toList()
    private val roleHeldValues = listOf(false, true)

    @Test
    fun `responding allow-only action allows for all incoming caller and role states`() {
        for (direction in listOf(CallScreeningDirection.INCOMING)) {
            for (caller in availabilities) {
                for (roleHeld in roleHeldValues) {
                    val decision = decideCallScreening(
                        direction = direction,
                        callerAvailability = caller,
                        roleHeld = roleHeld,
                        screeningResponds = true,
                        screeningDisallows = false,
                    )
                    assertEquals(
                        "direction=$direction caller=$caller roleHeld=$roleHeld",
                        CallScreeningDecision.RESPOND_ALLOW,
                        decision,
                    )
                }
            }
        }
    }

    @Test
    fun `responding disallow action disallows for all incoming caller and role states`() {
        for (direction in listOf(CallScreeningDirection.INCOMING)) {
            for (caller in availabilities) {
                for (roleHeld in roleHeldValues) {
                    val decision = decideCallScreening(
                        direction = direction,
                        callerAvailability = caller,
                        roleHeld = roleHeld,
                        screeningResponds = true,
                        screeningDisallows = true,
                    )
                    assertEquals(
                        "direction=$direction caller=$caller roleHeld=$roleHeld",
                        CallScreeningDecision.RESPOND_DISALLOW,
                        decision,
                    )
                }
            }
        }
    }

    @Test
    fun `no-response action responds allow for incoming and delegates for outgoing`() {
        // Ring-wait fix (cellular lane): INCOMING with a no-response mapped
        // action (coordinator NoResponse, e.g. CALL_SCREENING role not held
        // while Telecom bound us as default dialer) must fail open with a
        // prompt RESPOND_ALLOW instead of delegating by silence, which made
        // Telecom wait out its 5000ms screening timeout before ringing.
        // OUTGOING is unchanged: it still delegates WITHOUT responding -
        // Telecom proceeds with default handling for outgoing calls and
        // screening must never answer them.
        for (caller in availabilities) {
            for (roleHeld in roleHeldValues) {
                assertEquals(
                    "direction=INCOMING caller=$caller roleHeld=$roleHeld",
                    CallScreeningDecision.RESPOND_ALLOW,
                    decideCallScreening(
                        direction = CallScreeningDirection.INCOMING,
                        callerAvailability = caller,
                        roleHeld = roleHeld,
                        screeningResponds = false,
                        screeningDisallows = false,
                    ),
                )
                assertEquals(
                    "direction=OUTGOING caller=$caller roleHeld=$roleHeld",
                    CallScreeningDecision.NO_RESPONSE_DELEGATE_TO_DEFAULT,
                    decideCallScreening(
                        direction = CallScreeningDirection.OUTGOING,
                        callerAvailability = caller,
                        roleHeld = roleHeld,
                        screeningResponds = false,
                        screeningDisallows = false,
                    ),
                )
            }
        }
    }

    @Test
    fun `unknown direction responds allow even when the action does not respond or disallows`() {
        // An unattributable direction (some OEMs report DIRECTION_UNKNOWN on
        // real incoming calls) fails open with one explicit ALLOW: it is never
        // screened, so it can never be rejected, whatever the mapped action says.
        for (caller in availabilities) {
            for (roleHeld in roleHeldValues) {
                for (responds in roleHeldValues) {
                    for (disallows in roleHeldValues) {
                        assertEquals(
                            "caller=$caller roleHeld=$roleHeld responds=$responds disallows=$disallows",
                            CallScreeningDecision.RESPOND_ALLOW,
                            decideCallScreening(
                                direction = CallScreeningDirection.UNKNOWN,
                                callerAvailability = caller,
                                roleHeld = roleHeld,
                                screeningResponds = responds,
                                screeningDisallows = disallows,
                            ),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `platform call direction codes map to screening directions`() {
        // Mirrors android.telecom.Call.Details (verified against android-36
        // android.jar): DIRECTION_INCOMING=0, DIRECTION_OUTGOING=1,
        // DIRECTION_UNKNOWN=-1. Unmapped/future codes fail open as UNKNOWN.
        assertEquals(
            CallScreeningDirection.INCOMING,
            directionForCallDirection(CallDirectionCode.INCOMING),
        )
        assertEquals(
            CallScreeningDirection.OUTGOING,
            directionForCallDirection(CallDirectionCode.OUTGOING),
        )
        assertEquals(
            CallScreeningDirection.UNKNOWN,
            directionForCallDirection(CallDirectionCode.UNKNOWN),
        )
        for (garbage in listOf(2, 3, -2, Int.MAX_VALUE, Int.MIN_VALUE)) {
            assertEquals(
                "code=$garbage",
                CallScreeningDirection.UNKNOWN,
                directionForCallDirection(garbage),
            )
        }
        // The mirrored codes are the platform values.
        assertEquals(0, CallDirectionCode.INCOMING)
        assertEquals(1, CallDirectionCode.OUTGOING)
        assertEquals(-1, CallDirectionCode.UNKNOWN)
    }

    @Test
    fun `incoming available caller with role held mirrors current allow-only respond path`() {
        // Pin the exact production-shaped case: incoming call, number present,
        // role held (coordinator gate satisfied) -> coordinator returns an
        // allow response and the service responds allow.
        assertEquals(
            CallScreeningDecision.RESPOND_ALLOW,
            decideCallScreening(
                direction = CallScreeningDirection.INCOMING,
                callerAvailability = CallerAvailability.AVAILABLE,
                roleHeld = true,
                screeningResponds = true,
                screeningDisallows = false,
            ),
        )
    }

    @Test
    fun `incoming unknown caller mirrors current allow-only respond path`() {
        // Unknown/missing/restricted presentation is still allowed by the
        // current pass-through behavior (service/coordinator fail open).
        assertEquals(
            CallScreeningDecision.RESPOND_ALLOW,
            decideCallScreening(
                direction = CallScreeningDirection.INCOMING,
                callerAvailability = CallerAvailability.UNKNOWN,
                roleHeld = true,
                screeningResponds = true,
                screeningDisallows = false,
            ),
        )
    }

    @Test
    fun `outgoing direction delegates to default without responding`() {
        // onScreenCall is not invoked for outgoing calls by platform contract;
        // if a non-incoming call is ever delivered, the extracted decision
        // (and the service's API 29+ callDirection guard) must not respond
        // ALLOW - Telecom proceeds with default handling instead.
        assertEquals(
            CallScreeningDecision.NO_RESPONSE_DELEGATE_TO_DEFAULT,
            decideCallScreening(
                direction = CallScreeningDirection.OUTGOING,
                callerAvailability = CallerAvailability.AVAILABLE,
                roleHeld = true,
                screeningResponds = true,
                screeningDisallows = false,
            ),
        )
        // Direction wins over a responding disallow action too.
        assertEquals(
            CallScreeningDecision.NO_RESPONSE_DELEGATE_TO_DEFAULT,
            decideCallScreening(
                direction = CallScreeningDirection.OUTGOING,
                callerAvailability = CallerAvailability.AVAILABLE,
                roleHeld = true,
                screeningResponds = true,
                screeningDisallows = true,
            ),
        )
    }

    @Test
    fun `role not held incoming no-response responds allow at service boundary`() {
        // Ring-wait fix (cellular lane): role loss is still enforced by the
        // coordinator snapshot (it returns NoResponse and runs no deny
        // rules), but at this service boundary an INCOMING no-response
        // outcome must now fail open with RESPOND_ALLOW - the coordinator
        // outcome and #35 gates are unchanged, only the respond boundary
        // translates silence into a prompt ALLOW so Telecom does not wait
        // out its 5s screening timeout on a call bound to us as default
        // dialer without the screening role. OUTGOING still delegates.
        assertEquals(
            CallScreeningDecision.RESPOND_ALLOW,
            decideCallScreening(
                direction = CallScreeningDirection.INCOMING,
                callerAvailability = CallerAvailability.AVAILABLE,
                roleHeld = false,
                screeningResponds = false,
                screeningDisallows = false,
            ),
        )
    }
}
