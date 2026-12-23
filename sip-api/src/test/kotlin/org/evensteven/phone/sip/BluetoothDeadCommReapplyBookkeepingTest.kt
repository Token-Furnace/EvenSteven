package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831-followup P1+P2 sequences for [BluetoothDeadCommReapplyBookkeeping]:
 * the pure bookkeeping behind the engine's callback-driven dead-comm
 * re-apply. The engine wiring (claim before post, comm read only inside
 * the posted block, finish in `finally`) is pinned separately in
 * BluetoothRouteCallStartWiringTest (app); these tests drive the exact
 * proven sequences against the bookkeeper itself.
 */
class BluetoothDeadCommReapplyBookkeepingTest {

    private fun applyOnce(bookkeeping: BluetoothDeadCommReapplyBookkeeping, key: String) {
        // One full posted attempt as the engine runs it: claim at callback
        // time, record when the posted recheck decides to apply, release
        // the in-flight claim when the attempt finishes.
        assertTrue("claim for $key", bookkeeping.tryClaim(key))
        bookkeeping.recordAttempt(key)
        bookkeeping.finishClaim(key)
    }

    @Test
    fun p1_secondDistinctCallbackAfterFailedAttemptIsNotSkipped() {
        // Proven P1 sequence: attempt 1 finishes with the comm device still
        // not Bluetooth (no comm-Bluetooth observation, cycle still ON).
        // The old one-shot set kept the key forever in that state, so the
        // second distinct callback was silently skipped. Here finishing
        // releases only the in-flight claim; the next claim must succeed.
        val bookkeeping = BluetoothDeadCommReapplyBookkeeping()
        applyOnce(bookkeeping, "call-1")
        assertEquals(1, bookkeeping.attemptsFor("call-1"))
        assertFalse(bookkeeping.isClaimInFlight("call-1"))
        applyOnce(bookkeeping, "call-1")
        assertEquals(2, bookkeeping.attemptsFor("call-1"))
    }

    @Test
    fun p1_attemptBudgetIsBoundedPerEpisode() {
        // Storm bound retained: at most MAX_ATTEMPTS_PER_EPISODE applied
        // attempts per mismatch episode, however many callbacks arrive.
        val bookkeeping = BluetoothDeadCommReapplyBookkeeping()
        repeat(BluetoothDeadCommReapplyBookkeeping.MAX_ATTEMPTS_PER_EPISODE) {
            applyOnce(bookkeeping, "call-1")
        }
        assertEquals(
            BluetoothDeadCommReapplyBookkeeping.MAX_ATTEMPTS_PER_EPISODE,
            bookkeeping.attemptsFor("call-1")
        )
        assertFalse("budget spent: no further claim in this episode", bookkeeping.tryClaim("call-1"))
        assertFalse(bookkeeping.isClaimInFlight("call-1"))
    }

    @Test
    fun p2_inFlightClaimDedupesConcurrentCallbacksWithoutConsumingBudget() {
        // While a posted attempt is in flight, concurrent callbacks claim
        // nothing (and consume no budget); only recordAttempt counts, and
        // the engine calls it only after the in-post comm recheck decides
        // to apply — a callback-time Bluetooth read consumes nothing.
        val bookkeeping = BluetoothDeadCommReapplyBookkeeping()
        assertTrue(bookkeeping.tryClaim("call-1"))
        assertFalse(bookkeeping.tryClaim("call-1"))
        assertEquals(0, bookkeeping.attemptsFor("call-1"))
        bookkeeping.recordAttempt("call-1")
        bookkeeping.finishClaim("call-1")
        assertEquals(1, bookkeeping.attemptsFor("call-1"))
    }

    @Test
    fun resetOnCommBluetoothObservationRestoresBudget() {
        // Episode healed (comm reads Bluetooth inside the posted recheck or
        // at apply start): fresh budget for the next dead-comm episode.
        val bookkeeping = BluetoothDeadCommReapplyBookkeeping()
        repeat(BluetoothDeadCommReapplyBookkeeping.MAX_ATTEMPTS_PER_EPISODE) {
            applyOnce(bookkeeping, "call-1")
        }
        assertFalse(bookkeeping.tryClaim("call-1"))
        bookkeeping.resetEpisode("call-1")
        assertEquals(0, bookkeeping.attemptsFor("call-1"))
        applyOnce(bookkeeping, "call-1")
        assertEquals(1, bookkeeping.attemptsFor("call-1"))
    }

    @Test
    fun resetOnLeavingBluetoothAndOnCallEndRestoresBudget() {
        // Leave-Bluetooth (cycle leaves ON_BLUETOOTH) and call end route to
        // the same resetEpisode the engine already used for its old set.
        val bookkeeping = BluetoothDeadCommReapplyBookkeeping()
        applyOnce(bookkeeping, "call-1")
        applyOnce(bookkeeping, "call-2")
        bookkeeping.resetEpisode("call-1")
        assertEquals(0, bookkeeping.attemptsFor("call-1"))
        assertEquals(1, bookkeeping.attemptsFor("call-2"))
        bookkeeping.resetEpisode("call-2")
        assertEquals(0, bookkeeping.attemptsFor("call-2"))
        assertFalse(bookkeeping.isClaimInFlight("call-2"))
    }

    @Test
    fun resetWhileInFlightReleasesClaim() {
        val bookkeeping = BluetoothDeadCommReapplyBookkeeping()
        assertTrue(bookkeeping.tryClaim("call-1"))
        bookkeeping.resetEpisode("call-1")
        assertFalse(bookkeeping.isClaimInFlight("call-1"))
        assertTrue("claimable again after reset", bookkeeping.tryClaim("call-1"))
    }

    @Test
    fun budgetsArePerCallKey() {
        val bookkeeping = BluetoothDeadCommReapplyBookkeeping(maxAttemptsPerEpisode = 1)
        applyOnce(bookkeeping, "call-1")
        assertFalse(bookkeeping.tryClaim("call-1"))
        assertTrue("other call unaffected", bookkeeping.tryClaim("call-2"))
    }

    @Test
    fun finishClaimIsIdempotentAndRetainsCount() {
        val bookkeeping = BluetoothDeadCommReapplyBookkeeping()
        applyOnce(bookkeeping, "call-1")
        bookkeeping.finishClaim("call-1")
        bookkeeping.finishClaim("never-claimed")
        assertEquals(1, bookkeeping.attemptsFor("call-1"))
        assertEquals(0, bookkeeping.attemptsFor("never-claimed"))
    }

    @Test
    fun nonPositiveBudgetIsRejected() {
        for (bad in listOf(0, -1)) {
            var rejected = false
            try {
                BluetoothDeadCommReapplyBookkeeping(maxAttemptsPerEpisode = bad)
            } catch (expected: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("maxAttemptsPerEpisode=$bad must be rejected", rejected)
        }
    }
}
