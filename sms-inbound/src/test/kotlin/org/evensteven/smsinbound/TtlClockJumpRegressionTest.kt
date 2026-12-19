package org.evensteven.smsinbound

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #608 regression tests: TTL math must be single-clock and
 * non-stretching. The assembly clock (`now`, the injected elapsed/monotonic
 * clock in production) and `part.receivedAt` (wire identity/generation only)
 * are driven decoupled, exactly like the production call
 * `InboundAssembly.onPart(state, part, now, log = log)`.
 *
 * Fake clock scenarios (partTtlMillis = completedTtlMillis = 1000):
 * - forward wall jump in receivedAt (identity) must not expire pending
 *   multipart parts instantly nor age a completed reference early;
 * - backward jump of the assembly clock must not stretch TTLs (negative age
 *   expires instead of being kept);
 * - normal drip within TTLs assembles;
 * - completed purge uses the same clock domain (0..TTL).
 */
class TtlClockJumpRegressionTest {

    private val ttl = 1000L
    private val config = InboundConfig(
        partTtlMillis = ttl,
        completedTtlMillis = ttl,
    )

    private fun submit(state: InboundState, part: IncomingPart, now: Long): AssemblyResult =
        InboundAssembly.onPart(state = state, part = part, now = now, log = {})

    // ---- forward wall jump (wire identity only) -------------------------

    @Test
    fun forwardWallJumpMustNotExpirePendingMultipartPartsInstantly() {
        var state = InboundAssembly.initial(config)
        val wall0 = 1_000_000_000L
        // part 0 arrives; assembly clock E0, wire wall stamp W0.
        val r0 = submit(state, IncomingPart(1, "+15550001111", 7, 0, 2, "A", wall0), now = 1000L)
        assertEquals(PartOutcome.ACCEPTED, r0.outcome)
        assertNull(r0.assembled)
        state = r0.state
        assertTrue("part 0 must stay pending", state.pending.isNotEmpty())

        // The device wall clock jumps far forward between deliveries
        // (> TTL); the monotonic assembly clock barely moved (+1ms).
        val r1 = submit(
            state,
            IncomingPart(1, "+15550001111", 7, 1, 2, "B", wall0 + 100 * ttl),
            now = 1001L,
        )
        assertEquals(PartOutcome.ACCEPTED, r1.outcome)
        assertNotNull("multipart must assemble across the wall jump", r1.assembled)
        assertEquals("AB", r1.assembled?.body)
    }

    @Test
    fun forwardWallJumpMustNotAcceptReplayedReferenceEarly() {
        var state = InboundAssembly.initial(config)
        // Complete reference 7 within its TTL.
        val c0 = submit(state, IncomingPart(1, "+15550001111", 7, 0, 1, "full", 1_000_000_000L), now = 1000L)
        assertEquals(PartOutcome.ACCEPTED, c0.outcome)
        assertNotNull(c0.assembled)
        state = c0.state
        assertTrue("completed marker must exist", state.completed.isNotEmpty())

        // Wall jumps forward; assembly clock still inside the completed TTL.
        val replay = submit(
            state,
            IncomingPart(1, "+15550001111", 7, 0, 1, "full", 1_000_000_000L + 100 * ttl),
            now = 1500L,
        )
        assertEquals(
            "replayed reference inside completed TTL must stay DUPLICATE",
            PartOutcome.DUPLICATE, replay.outcome)
    }

    // ---- backward jump must not stretch TTLs ----------------------------

    @Test
    fun backwardClockJumpMustNotStretchPendingTtl() {
        var state = InboundAssembly.initial(config)
        val p0 = submit(state, IncomingPart(1, "+15550001111", 7, 0, 2, "A", 500L), now = 1000L)
        state = p0.state
        assertTrue(state.pending.isNotEmpty())
        // Clock jumps backward: ages go negative. A stretched TTL would keep
        // the stale pending message forever; it must expire instead.
        val p1 = submit(state, IncomingPart(1, "+15550001111", 7, 1, 2, "B", 600L), now = 100L)
        assertEquals(PartOutcome.ACCEPTED, p1.outcome)
        assertNull("stale pending must expire on backward jump", p1.assembled)
        assertTrue(
            "backward jump must purge the stale part 0",
            p1.state.pending.values.none { it.parts.containsValue("A") })
    }

    @Test
    fun backwardClockJumpMustNotStretchCompletedTtl() {
        var state = InboundAssembly.initial(config)
        val c0 = submit(state, IncomingPart(1, "+15550001111", 7, 0, 1, "full", 500L), now = 1000L)
        state = c0.state
        assertTrue(state.completed.isNotEmpty())
        // Backward jump: negative age must expire the completed key, not
        // stretch it past its TTL.
        val replay = submit(
            state,
            IncomingPart(1, "+15550001111", 7, 0, 1, "full", 600L),
            now = 900L,
        )
        assertEquals(
            "completed key with negative age must expire, not stretch",
            PartOutcome.ACCEPTED, replay.outcome)
        assertEquals("full", replay.assembled?.body)
    }

    // ---- normal drip within TTLs ----------------------------------------

    @Test
    fun normalDripAssemblesWithinTtls() {
        var state = InboundAssembly.initial(config)
        var last: AssemblyResult? = null
        val drip = listOf(0 to "A", 1 to "B", 2 to "C")
        var now = 1000L
        for ((index, body) in drip) {
            last = submit(state, IncomingPart(1, "+15550001111", 9, index, 3, body, now), now = now)
            state = last!!.state
            now += 300 // idle gap inside partTtlMillis
        }
        assertEquals(PartOutcome.ACCEPTED, last!!.outcome)
        assertEquals("ABC", last!!.assembled?.body)
    }

    @Test
    fun slowDripBeyondTotalTtlExpires() {
        var state = InboundAssembly.initial(config)
        val first = submit(state, IncomingPart(1, "+15550001111", 9, 0, 3, "A", 1000L), now = 1000L)
        state = first.state
        val mid = submit(state, IncomingPart(1, "+15550001111", 9, 1, 3, "B", 1300L), now = 1300L)
        state = mid.state
        // idle gap still inside partTtlMillis, but total age passes it:
        // fresh parts can never keep a day-0 part alive.
        val last = submit(state, IncomingPart(1, "+15550001111", 9, 2, 3, "C", 2200L), now = 2200L)
        assertEquals(PartOutcome.ACCEPTED, last.outcome)
        assertNull("day-0 part must not survive the total TTL", last.assembled)
        assertTrue(
            "expired early parts must be purged",
            last.state.pending.values.none { it.parts.containsValue("A") })
    }

    // ---- completed TTL purge same clock ----------------------------------

    @Test
    fun completedTtlPurgeSameClock() {
        var state = InboundAssembly.initial(config)
        val c0 = submit(state, IncomingPart(1, "+15550001111", 7, 0, 1, "full", 1000L), now = 1000L)
        state = c0.state
        // inside TTL: replay is DUPLICATE
        val inside = submit(state, IncomingPart(1, "+15550001111", 7, 0, 1, "full", 1100L), now = 1500L)
        assertEquals(PartOutcome.DUPLICATE, inside.outcome)
        // exactly at TTL boundary: still DUPLICATE (age == TTL kept)
        val atBoundary = submit(state, IncomingPart(1, "+15550001111", 7, 0, 1, "full", 1100L), now = 2000L)
        assertEquals(PartOutcome.DUPLICATE, atBoundary.outcome)
        // beyond TTL: purged, reference accepted again
        val beyond = submit(state, IncomingPart(1, "+15550001111", 7, 0, 1, "full2", 1100L), now = 2001L)
        assertEquals(PartOutcome.ACCEPTED, beyond.outcome)
        assertNotNull(beyond.assembled)
    }
}
