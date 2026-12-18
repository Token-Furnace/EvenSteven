package org.evensteven.phone.telecom

import org.evensteven.phone.screening.IncomingCall
import org.evensteven.phone.screening.RejectReason
import org.evensteven.phone.screening.ScreeningCallResponse
import org.evensteven.phone.screening.ScreeningOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Exactly-once respond coverage for the production screening callback core
 * ([screenAndRespondOnce], extracted from
 * [ScreeningCallScreeningService.onScreenCall]).
 *
 * The respond sink is the counter: every path invokes it at most once, and
 * only with an actual response - the delegate paths (outgoing guard,
 * NoResponse outcome) invoke it zero times. The Android framework stays in
 * the service adapter, so here the response type is [ScreeningCallResponse]
 * and the platform conversion is the identity (the service passes
 * `toPlatformCallResponse`).
 */
class ScreeningRespondOnceTest {

    private val call = IncomingCall(number = "+15550100")

    private class Recorder {
        val responded = mutableListOf<ScreeningCallResponse>()
        val coordinated = mutableListOf<IncomingCall>()
    }

    private fun runScreen(
        coordinator: (IncomingCall) -> ScreeningOutcome,
        direction: CallScreeningDirection = CallScreeningDirection.INCOMING,
        callerAvailability: () -> CallerAvailability = { CallerAvailability.AVAILABLE },
        incomingCall: () -> IncomingCall = { call },
        toResponse: (ScreeningCallResponse) -> ScreeningCallResponse = { it },
    ): Recorder {
        val recorder = Recorder()
        screenAndRespondOnce(
            direction = direction,
            callerAvailability = callerAvailability,
            incomingCall = incomingCall,
            coordinator = { incoming ->
                recorder.coordinated += incoming
                coordinator(incoming)
            },
            toResponse = toResponse,
            respond = { recorder.responded += it },
        )
        return recorder
    }

    @Test
    fun `incoming allow responds exactly once with allow`() {
        val recorder = runScreen(coordinator = { ScreeningOutcome.Allow })
        assertEquals(listOf(ScreeningCallResponse.ALLOW), recorder.responded)
        assertEquals(listOf(call), recorder.coordinated)
    }

    @Test
    fun `incoming no-response delegates without responding`() {
        // The coordinator's safe role-loss outcome maps to NO_RESPONSE: the
        // sink must not be invoked, so Telecom proceeds with the call.
        val recorder = runScreen(coordinator = { ScreeningOutcome.NoResponse })
        assertTrue(recorder.responded.isEmpty())
        assertEquals(1, recorder.coordinated.size)
    }

    @Test
    fun `outgoing call consults nothing and responds nothing`() {
        var inputsRead = 0
        val recorder = runScreen(
            coordinator = { ScreeningOutcome.Allow },
            direction = CallScreeningDirection.OUTGOING,
            callerAvailability = {
                inputsRead++
                CallerAvailability.AVAILABLE
            },
            incomingCall = {
                inputsRead++
                call
            },
        )
        assertTrue(recorder.responded.isEmpty())
        assertTrue(recorder.coordinated.isEmpty())
        assertEquals(0, inputsRead)
    }

    @Test
    fun `unknown direction responds allow once without consulting anything`() {
        // DIRECTION_UNKNOWN (-1) is reported by some OEMs on real incoming
        // calls. It is unattributable, so it must fail open with exactly one
        // explicit ALLOW response: the coordinator never runs (so no policy can
        // reject it) and no input thunk is read (so no timeout path is entered).
        var inputsRead = 0
        val recorder = runScreen(
            coordinator = { throw AssertionError("coordinator must not run for UNKNOWN") },
            direction = CallScreeningDirection.UNKNOWN,
            callerAvailability = {
                inputsRead++
                CallerAvailability.AVAILABLE
            },
            incomingCall = {
                inputsRead++
                call
            },
        )
        assertEquals(listOf(ScreeningCallResponse.ALLOW), recorder.responded)
        assertTrue(recorder.coordinated.isEmpty())
        assertEquals(0, inputsRead)
    }

    @Test
    fun `unknown direction conversion failure still responds allow once`() {
        // The ALLOW conversion happens inside the same catch-covered block as
        // the normal path: a throwing builder is retried once with ALLOW and
        // the respond sink still sees exactly one response.
        var conversions = 0
        val recorder = runScreen(
            coordinator = { ScreeningOutcome.SilentReject(RejectReason.WITHHELD) },
            direction = CallScreeningDirection.UNKNOWN,
            toResponse = { response ->
                conversions++
                if (conversions == 1) throw IllegalStateException("builder")
                response
            },
        )
        assertEquals(2, conversions)
        assertEquals(listOf(ScreeningCallResponse.ALLOW), recorder.responded)
        assertTrue(recorder.coordinated.isEmpty())
    }

    @Test
    fun `coordinator failure responds allow exactly once`() {
        val recorder = runScreen(coordinator = { throw IllegalStateException("coordinator") })
        assertEquals(listOf(ScreeningCallResponse.ALLOW), recorder.responded)
    }

    @Test
    fun `incoming reject responds exactly once with disallow`() {
        val recorder = runScreen(
            coordinator = { ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY) },
        )
        val response = recorder.responded.single()
        assertEquals(ScreeningCallResponse.REJECT, response)
        assertTrue(response.disallowCall)
    }

    @Test
    fun `silent reject responds exactly once with silent disallow`() {
        val recorder = runScreen(
            coordinator = { ScreeningOutcome.SilentReject(RejectReason.WITHHELD) },
        )
        assertEquals(listOf(ScreeningCallResponse.SILENT_REJECT), recorder.responded)
    }

    @Test
    fun `call mapping failure responds allow exactly once`() {
        val recorder = runScreen(
            coordinator = { ScreeningOutcome.Allow },
            incomingCall = { throw IllegalArgumentException("bad details") },
        )
        assertEquals(listOf(ScreeningCallResponse.ALLOW), recorder.responded)
        assertTrue(recorder.coordinated.isEmpty())
    }

    @Test
    fun `caller availability failure responds allow exactly once`() {
        val recorder = runScreen(
            coordinator = { ScreeningOutcome.Allow },
            callerAvailability = { throw SecurityException("bad details") },
        )
        assertEquals(listOf(ScreeningCallResponse.ALLOW), recorder.responded)
    }

    @Test
    fun `identity lookup failure at the production boundary responds allow exactly once`() {
        // #36 boundary pin: in production the incomingCall thunk is the
        // service-side mapping (permission check + Call.Details reads +
        // callerIdentity). A lookup-style SecurityException escaping that
        // thunk must fail open to exactly one ALLOW — never a rejection,
        // never a crash, never a hung callback — and the coordinator must
        // not run on an identity we could not read.
        val recorder = runScreen(
            coordinator = { ScreeningOutcome.Allow },
            incomingCall = { throw SecurityException("contacts lookup denied") },
        )
        assertEquals(listOf(ScreeningCallResponse.ALLOW), recorder.responded)
        assertTrue(recorder.coordinated.isEmpty())
    }

    @Test
    fun `availability lookup failure after coordinator still responds allow exactly once`() {
        // Pins evaluation order: the coordinator runs first (availability is
        // read afterwards, inside the same catch-covered block), so its
        // failure mode still yields exactly one ALLOW and never a rejection
        // derived from a half-read call.
        val recorder = runScreen(
            coordinator = { ScreeningOutcome.Allow },
            callerAvailability = { throw SecurityException("bad details") },
        )
        assertEquals(listOf(ScreeningCallResponse.ALLOW), recorder.responded)
        assertEquals(1, recorder.coordinated.size)
    }

    @Test
    fun `both input thunks failing still responds allow exactly once`() {
        // incomingCall is evaluated first: when it throws, the availability
        // thunk must not be evaluated at all, and the sink still sees one ALLOW.
        var availabilityReads = 0
        val recorder = runScreen(
            coordinator = { ScreeningOutcome.Allow },
            incomingCall = { throw SecurityException("contacts lookup denied") },
            callerAvailability = {
                availabilityReads++
                CallerAvailability.AVAILABLE
            },
        )
        assertEquals(listOf(ScreeningCallResponse.ALLOW), recorder.responded)
        assertTrue(recorder.coordinated.isEmpty())
        assertEquals(0, availabilityReads)
    }

    @Test
    fun `response conversion failure still responds allow exactly once`() {
        val recorder = runScreen(
            coordinator = { ScreeningOutcome.Reject(RejectReason.UNKNOWN) },
            toResponse = { response ->
                if (response == ScreeningCallResponse.REJECT) {
                    throw IllegalStateException("builder")
                }
                response
            },
        )
        assertEquals(listOf(ScreeningCallResponse.ALLOW), recorder.responded)
    }

    @Test
    fun `respond failure propagates without a second response`() {
        val responded = mutableListOf<ScreeningCallResponse>()
        try {
            screenAndRespondOnce(
                direction = CallScreeningDirection.INCOMING,
                callerAvailability = { CallerAvailability.UNKNOWN },
                incomingCall = { call },
                coordinator = { ScreeningOutcome.Allow },
                toResponse = { it },
                respond = {
                    responded += it
                    throw IllegalStateException("respond failed")
                },
            )
            fail("respond failure must propagate")
        } catch (expected: IllegalStateException) {
            assertEquals("respond failed", expected.message)
        }
        assertEquals(listOf(ScreeningCallResponse.ALLOW), responded)
    }

    @Test
    fun `no path responds more than once and no-response never responds`() {
        val outcomes = listOf(
            ScreeningOutcome.Allow,
            ScreeningOutcome.NoResponse,
            ScreeningOutcome.Reject(RejectReason.UNKNOWN),
            ScreeningOutcome.SilentReject(RejectReason.WITHHELD),
        )
        for (direction in CallScreeningDirection.entries) {
            for (outcome in outcomes) {
                val recorder = runScreen(coordinator = { outcome }, direction = direction)
                assertTrue(
                    "direction=$direction outcome=$outcome responded=${recorder.responded}",
                    recorder.responded.size <= 1,
                )
                assertTrue(
                    "direction=$direction outcome=$outcome responded=${recorder.responded}",
                    recorder.responded.none { it == ScreeningCallResponse.NO_RESPONSE },
                )
            }
        }
    }
}
