package org.evensteven.phone.telecom

import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.IncomingCall
import org.evensteven.phone.screening.RoleSnapshot
import org.evensteven.phone.screening.ScreeningCallResponse
import org.evensteven.phone.screening.ScreeningCallResponseMapper
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.ScreeningCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Exactly-once contract of the screening-service respond site.
 *
 * The Android adapter (ScreeningCallScreeningService) is a thin shell around
 * the shared coordinator, the mapped response and [ScreeningRespondOnce]; the
 * callback itself cannot run on the JVM without Robolectric, so these tests
 * drive the same pure pipeline the adapter runs, per call identity:
 *
 *   IncomingCall -> ScreeningCoordinator -> ScreeningOutcome
 *     -> ScreeningCallResponseMapper -> decideCallScreening -> gate
 *
 * covering duplicate deliveries, role loss between calls, withheld/unknown
 * policy and simultaneous callbacks.
 */
class ScreeningRespondOnceTest {

    /** The pure half of one screening-service callback. */
    private class Harness(
        var roleHeld: Boolean = true,
        var config: ScreeningConfig = ScreeningConfig(enabled = true),
    ) {
        private val coordinator = ScreeningCoordinator(
            snapshots = { now ->
                RoleSnapshot(
                    takenAtMs = now,
                    sdkInt = 34,
                    roleAvailable = true,
                    roleHeld = roleHeld,
                    ownComponentEligible = roleHeld,
                    screeningPermissionGranted = roleHeld,
                )
            },
            configProvider = { config },
            clockMs = { 0L },
        )
        private val gate = ScreeningRespondOnce()
        val sent = mutableListOf<ScreeningCallResponse>()

        fun onScreenCall(callKey: String, call: IncomingCall): ScreeningCallResponse? {
            val response = ScreeningCallResponseMapper.map(coordinator.onIncomingCall(call))
            val decision = decideCallScreening(
                direction = CallScreeningDirection.INCOMING,
                callerAvailability = CallerAvailability.AVAILABLE,
                roleHeld = roleHeld,
                screeningResponds = response.respond,
                screeningDisallows = response.disallowCall,
            )
            return gate.onScreenCall(callKey, decision, response).also {
                if (it != null) sent += it
            }
        }
    }

    private fun call(
        number: String? = "+15551234567",
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
        identity: CallerIdentity = CallerIdentity.Unsaved,
    ) = IncomingCall(number = number, presentation = presentation, identity = identity)

    // ---------- duplicates ----------

    @Test
    fun duplicateOnScreenCallForSameCallRespondsExactlyOnce() {
        val h = Harness()
        assertEquals(ScreeningCallResponse.ALLOW, h.onScreenCall("call-1", call()))
        assertNull("second delivery must be a no-op", h.onScreenCall("call-1", call()))
        assertEquals(listOf(ScreeningCallResponse.ALLOW), h.sent)
    }

    @Test
    fun duplicateIsSuppressedEvenWhenTheSecondDecisionWouldDisallow() {
        // A late duplicate must never replace or double the first answer,
        // even if policy would now reject the same call.
        val h = Harness()
        assertNotNull(h.onScreenCall("call-1", call()))
        h.config = ScreeningConfig(enabled = true, explicitDeny = setOf("+15551234567"))
        assertNull(h.onScreenCall("call-1", call()))
        assertEquals(1, h.sent.size)
    }

    @Test
    fun simultaneousCallsEachRespondOnce() {
        val h = Harness()
        assertNotNull(h.onScreenCall("call-1", call()))
        assertNotNull(h.onScreenCall("call-2", call()))
        assertNull(h.onScreenCall("call-1", call()))
        assertNull(h.onScreenCall("call-2", call()))
        assertEquals(2, h.sent.size)
    }

    // ---------- role loss between calls ----------

    @Test
    fun roleLossBetweenCallsDelegatesToDefaultWithoutConsumingTheCall() {
        val h = Harness()
        assertNotNull(h.onScreenCall("call-1", call()))

        h.roleHeld = false
        assertNull("role lost: no response, Telecom proceeds", h.onScreenCall("call-2", call()))
        assertEquals(1, h.sent.size)

        // Role regained for the still-unanswered call: exactly one response.
        h.roleHeld = true
        assertNotNull(h.onScreenCall("call-2", call()))
        assertNull(h.onScreenCall("call-2", call()))
        assertEquals(2, h.sent.size)
    }

    @Test
    fun roleLossDoesNotResurrectAnAlreadyAnsweredCall() {
        val h = Harness()
        assertNotNull(h.onScreenCall("call-1", call()))
        h.roleHeld = false
        assertNull(h.onScreenCall("call-1", call()))
        assertEquals(1, h.sent.size)
    }

    // ---------- withheld / unknown policy ----------

    @Test
    fun withheldCallIsSilentlyRejectedOnceWhenOptedIn() {
        val h = Harness(config = ScreeningConfig(enabled = true, rejectWithheld = true))
        val withheld = call(presentation = CallerPresentation.WITHHELD)
        assertEquals(ScreeningCallResponse.SILENT_REJECT, h.onScreenCall("w-1", withheld))
        assertNull(h.onScreenCall("w-1", withheld))
    }

    @Test
    fun withheldCallRingsOnceWhenNotOptedIn() {
        val h = Harness()
        val withheld = call(presentation = CallerPresentation.WITHHELD)
        assertEquals(ScreeningCallResponse.ALLOW, h.onScreenCall("w-1", withheld))
        assertNull(h.onScreenCall("w-1", withheld))
    }

    @Test
    fun unknownPresentationFailsOpenToAllowOnce() {
        val h = Harness(config = ScreeningConfig(enabled = true, rejectUnknown = true))
        val unknown = call(presentation = CallerPresentation.UNKNOWN)
        assertEquals(ScreeningCallResponse.ALLOW, h.onScreenCall("u-1", unknown))
        assertNull(h.onScreenCall("u-1", unknown))
    }

    @Test
    fun unknownNumberIsSilentlyRejectedOnceWhenOptedIn() {
        val h = Harness(config = ScreeningConfig(enabled = true, rejectUnknown = true))
        assertEquals(ScreeningCallResponse.SILENT_REJECT, h.onScreenCall("u-1", call()))
        assertNull(h.onScreenCall("u-1", call()))
    }

    // ---------- gate details ----------

    @Test
    fun nonRespondingFlagNeverConsumesTheCall() {
        val gate = ScreeningRespondOnce()
        assertNull(
            gate.onScreenCall(
                "call-1",
                CallScreeningDecision.RESPOND_ALLOW,
                ScreeningCallResponse.NO_RESPONSE,
            )
        )
        assertEquals(
            ScreeningCallResponse.ALLOW,
            gate.onScreenCall(
                "call-1",
                CallScreeningDecision.RESPOND_ALLOW,
                ScreeningCallResponse.ALLOW,
            ),
        )
    }

    @Test
    fun concurrentDuplicateCallbacksRespondExactlyOnce() {
        val gate = ScreeningRespondOnce()
        val count = AtomicInteger()
        val pool = Executors.newFixedThreadPool(16)
        val ready = CountDownLatch(16)
        val go = CountDownLatch(1)
        repeat(16) {
            pool.submit {
                ready.countDown()
                go.await()
                val sent = gate.onScreenCall(
                    "call-1",
                    CallScreeningDecision.RESPOND_ALLOW,
                    ScreeningCallResponse.ALLOW,
                )
                if (sent != null) count.incrementAndGet()
            }
        }
        check(ready.await(10, TimeUnit.SECONDS))
        go.countDown()
        pool.shutdown()
        check(pool.awaitTermination(10, TimeUnit.SECONDS))
        assertEquals(1, count.get())
    }

    @Test
    fun retentionIsBoundedAndEvictsTheOldestIdentity() {
        val gate = ScreeningRespondOnce(maxRetainedCallIds = 2)
        fun respond(callKey: String) = gate.onScreenCall(
            callKey,
            CallScreeningDecision.RESPOND_ALLOW,
            ScreeningCallResponse.ALLOW,
        )
        assertNotNull(respond("a"))
        assertNotNull(respond("b"))
        assertNull(respond("b"))
        assertNotNull(respond("c"))
        assertEquals("memory stays bounded", 2, gate.retainedCount())
        // Documented bound: an identity evicted many calls later is fresh again.
        assertNotNull(respond("a"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonPositiveRetentionIsRejected() {
        ScreeningRespondOnce(maxRetainedCallIds = 0)
    }

    // ---------- call identity ----------

    @Test
    fun callKeyIsStableForDuplicatesAndDistinctAcrossCalls() {
        assertEquals("tel:+15551234567@5", screeningCallKey("tel:+15551234567", 5))
        assertEquals(
            "duplicate delivery repeats the key",
            screeningCallKey("tel:+15551234567", 5),
            screeningCallKey("tel:+15551234567", 5),
        )
        assertNotEquals(
            screeningCallKey("tel:+15551234567", 5),
            screeningCallKey("tel:+15551234567", 6),
        )
        assertNotEquals(
            screeningCallKey("tel:+15551234567", 5),
            screeningCallKey("tel:+15550000000", 5),
        )
    }

    @Test
    fun missingHandleStillYieldsANonBlankKey() {
        assertEquals("unknown@5", screeningCallKey(null, 5))
    }
}
