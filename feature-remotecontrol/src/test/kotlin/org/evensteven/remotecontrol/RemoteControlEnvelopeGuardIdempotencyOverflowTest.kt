package org.evensteven.remotecontrol

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Overflow eviction of the in-process idempotency ledger (#854 follow-up).
 *
 * `evictIdempotencyOverflow` must evict the deque head by its COMPOSITE key
 * (`keyId|requestId`), matching `idempotencyMap` keys, so map+deque stay
 * consistent and `maxIdempotencyEntries` actually caps the map.
 */
class RemoteControlEnvelopeGuardIdempotencyOverflowTest {

    private val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
    private val now = 1_000_000L

    private fun env(requestId: String, nonce: String, keyId: String = "k1", payload: String = "{}") =
        RemoteControlEnvelope(requestId, now, nonce, keyId, "dial", "+15550199", payload, "sig")

    private fun guard(
        maxIdempotencyEntries: Int,
        idempotencyTtlMs: Long = 3_600_000L,
        nonceTtlMs: Long = 3_600_000L,
        mono: () -> Long = { 500_000L },
    ): RemoteControlEnvelopeGuard = RemoteControlEnvelopeGuard(
        verifier = acceptAll,
        clockMs = { now },
        maxSkewMs = 30_000L,
        nonceTtlMs = nonceTtlMs,
        idempotencyTtlMs = idempotencyTtlMs,
        maxNonceEntries = 10_000,
        maxIdempotencyEntries = maxIdempotencyEntries,
        elapsedMs = mono,
    )

    @Test
    fun overflowEvictsOldestIdempotentEntryByCompositeKey() {
        val g = guard(maxIdempotencyEntries = 2)
        assertTrue(g.evaluate(env("r1", "n1")) is GuardOutcome.Accepted)
        assertTrue(g.evaluate(env("r2", "n2")) is GuardOutcome.Accepted)
        // Third accept with cap=2 must evict the oldest (r1) from map+deque.
        assertTrue(g.evaluate(env("r3", "n3")) is GuardOutcome.Accepted)

        // Evicted oldest: identical requestId+payload re-accepts as fresh.
        val fresh = g.evaluate(env("r1", "n4"))
        assertTrue(
            "expected evicted-oldest r1 to re-accept fresh, got $fresh",
            fresh is GuardOutcome.Accepted,
        )
    }

    @Test
    fun retainedEntriesStillDuplicateOrConflictAfterOverflow() {
        val g = guard(maxIdempotencyEntries = 2)
        assertTrue(g.evaluate(env("r1", "n1")) is GuardOutcome.Accepted)
        assertTrue(g.evaluate(env("r2", "n2")) is GuardOutcome.Accepted)
        assertTrue(g.evaluate(env("r3", "n3")) is GuardOutcome.Accepted)

        // Retained mid (r2): identical replay -> DuplicateIdempotent.
        val dupMid = g.evaluate(env("r2", "n4"))
        assertTrue(
            "expected retained r2 DuplicateIdempotent, got $dupMid",
            dupMid is GuardOutcome.DuplicateIdempotent,
        )
        // Retained newest (r3): identical replay -> DuplicateIdempotent.
        val dupNew = g.evaluate(env("r3", "n5"))
        assertTrue(
            "expected retained r3 DuplicateIdempotent, got $dupNew",
            dupNew is GuardOutcome.DuplicateIdempotent,
        )
        // Retained newest (r3), different payload -> IdempotencyConflict.
        val conflict = g.evaluate(env("r3", "n6", payload = "{\"other\":1}"))
        assertTrue(
            "expected retained r3 IdempotencyConflict on different payload, got $conflict",
            conflict is GuardOutcome.IdempotencyConflict,
        )
        // Evicted oldest (r1) is gone: different payload is also accepted fresh.
        val freshConflict = g.evaluate(env("r1", "n7", payload = "{\"other\":1}"))
        assertTrue(
            "expected evicted r1 fresh accept even with different payload, got $freshConflict",
            freshConflict is GuardOutcome.Accepted,
        )
    }

    @Test
    fun overflowEvictionIsPerCompositeKeyNotBareRequestId() {
        // Same requestId under two keys are independent entries; evicting the
        // oldest (k1) must not evict the k2 entry for the same requestId.
        val g = guard(maxIdempotencyEntries = 2)
        assertTrue(g.evaluate(env("rA", "n1", keyId = "k1")) is GuardOutcome.Accepted)
        assertTrue(g.evaluate(env("rA", "n2", keyId = "k2")) is GuardOutcome.Accepted)
        // Third accept evicts oldest = k1/rA (composite FIFO).
        assertTrue(g.evaluate(env("rB", "n3", keyId = "k1")) is GuardOutcome.Accepted)

        val k2dup = g.evaluate(env("rA", "n5", keyId = "k2"))
        assertTrue(
            "expected retained k2/rA DuplicateIdempotent, got $k2dup",
            k2dup is GuardOutcome.DuplicateIdempotent,
        )
        val k1fresh = g.evaluate(env("rA", "n4", keyId = "k1"))
        assertTrue(
            "expected evicted k1/rA fresh re-accept, got $k1fresh",
            k1fresh is GuardOutcome.Accepted,
        )
    }

    @Test
    fun capBoundsRetainedNewestAcrossManyAccepts() {
        val g = guard(maxIdempotencyEntries = 2)
        for (i in 1..5) {
            assertTrue(g.evaluate(env("r$i", "n$i")) is GuardOutcome.Accepted)
        }
        // Only the two newest (r4, r5) may be retained; r1..r3 evicted.
        // Retained replays first (they have no side effects).
        for (i in 4..5) {
            val out = g.evaluate(env("r$i", "replay-$i"))
            assertTrue("expected retained r$i DuplicateIdempotent, got $out", out is GuardOutcome.DuplicateIdempotent)
        }
        for (i in 1..3) {
            val out = g.evaluate(env("r$i", "replay-$i"))
            assertTrue("expected evicted r$i fresh re-accept, got $out", out is GuardOutcome.Accepted)
        }
    }

    @Test
    fun ttlExpiryStillWorksAfterOverflowEviction() {
        // Overflow must drain only the excess, not the whole deque: retained
        // entries must still expire via TTL afterwards.
        var mono = 500_000L
        val g = guard(maxIdempotencyEntries = 2, idempotencyTtlMs = 100L, nonceTtlMs = 100L, mono = { mono })
        assertTrue(g.evaluate(env("r1", "n1")) is GuardOutcome.Accepted)
        assertTrue(g.evaluate(env("r2", "n2")) is GuardOutcome.Accepted)
        assertTrue(g.evaluate(env("r3", "n3")) is GuardOutcome.Accepted) // evicts r1 (oldest)

        mono += 5_000L
        val expiredMid = g.evaluate(env("r2", "n4"))
        assertTrue(
            "expected retained-but-expired r2 fresh re-accept after TTL, got $expiredMid",
            expiredMid is GuardOutcome.Accepted,
        )
    }
}
