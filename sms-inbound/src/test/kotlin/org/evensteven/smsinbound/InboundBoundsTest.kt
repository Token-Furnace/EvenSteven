package org.evensteven.smsinbound

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** bounded caches, stale parts, ref reuse and restart duplicate. */
class InboundBoundsTest {
    private val day = 24 * 60 * 60 * 1000L

    @Test
    fun completedKeysExpireAfterTtl() {
        val harness = InboundHarness()
        harness.part(reference = 1, index = 0, total = 1, body = "m", at = 0)
        assertEquals(1, harness.state.completed.size)
        harness.part(reference = 99, index = 0, total = 2, body = "x", at = 365 * day)
        assertTrue(harness.state.completed.isEmpty())
    }

    @Test
    fun reusedReferenceAssemblesAgainAfterTtl() {
        val harness = InboundHarness()
        harness.part(reference = 7, index = 0, total = 1, body = "first", at = 0)
        val result = harness.part(reference = 7, index = 0, total = 1,
            body = "new", at = 400 * day)
        assertEquals(PartOutcome.ACCEPTED, result.outcome)
        assertEquals("new", result.assembled?.body)
        assertEquals(listOf("first", "new"), harness.state.saved.map { it.body })
    }

    @Test
    fun reusedReferenceWithinTtlIsDuplicate() {
        val harness = InboundHarness()
        harness.part(reference = 7, index = 0, total = 1, body = "first", at = 0)
        val result = harness.part(reference = 7, index = 0, total = 1,
            body = "second", at = 100)
        assertEquals(PartOutcome.DUPLICATE, result.outcome)
        assertEquals(1, harness.state.saved.size)
    }

    @Test
    fun stalePendingIsDiscardedAndNeverMixes() {
        val harness = InboundHarness()
        harness.part(reference = 7, index = 0, total = 2, body = "OLD", at = 0)
        val late = harness.part(reference = 7, index = 1, total = 2,
            body = "NEW", at = 365 * day)
        assertNull(late.assembled)
        assertEquals(mapOf(1 to "NEW"),
            harness.state.pending[MessageKey(1, "+100", 7)]?.parts)
        val fresh = harness.part(reference = 7, index = 0, total = 2,
            body = "F0", at = 365 * day + 1)
        assertEquals("F0NEW", fresh.assembled?.body)
    }

    @Test
    fun slowDripPartsDoNotKeepAStalePendingAlive() {
        val harness = InboundHarness()
        harness.part(reference = 7, index = 0, total = 3, body = "A", at = 0)
        harness.part(reference = 7, index = 1, total = 3, body = "B",
            at = 12 * 60 * 60 * 1000L)
        // At 24h+1 the day-0 part must be gone even though the last part is fresh.
        val result = harness.part(reference = 7, index = 2, total = 3,
            body = "C", at = day + 1)
        assertNull(result.assembled)
        assertTrue(harness.state.saved.isEmpty())
        assertEquals(mapOf(2 to "C"),
            harness.state.pending[MessageKey(1, "+100", 7)]?.parts)
    }

    @Test
    fun pendingBytesAreBoundedPerSubscription() {
        val harness = InboundHarness(config = InboundConfig(
            maxPendingBytesPerSubscription = 4096,
            maxPendingMessagesPerSubscription = 100))
        for (reference in 0 until 100) {
            harness.part(reference = reference, index = 0, total = 2,
                body = "A".repeat(1024), at = reference.toLong())
        }
        val bytes = harness.state.pending.values.sumOf { pending ->
            pending.parts.values.sumOf { it.toByteArray().size }
        }
        assertTrue("pending bytes $bytes exceed the cap", bytes <= 4096)
    }

    @Test
    fun pendingMessageCountIsBounded() {
        val harness = InboundHarness(config = InboundConfig(
            maxPendingMessagesPerSubscription = 5))
        for (reference in 0 until 50) {
            harness.part(reference = reference, index = 0, total = 2,
                body = "x", at = reference.toLong())
        }
        assertEquals(5, harness.state.pending.size)
    }

    @Test
    fun pendingEvictsOldestFirst() {
        val harness = InboundHarness(config = InboundConfig(
            maxPendingMessagesPerSubscription = 2))
        harness.part(reference = 1, index = 0, total = 2, body = "a", at = 1)
        harness.part(reference = 2, index = 0, total = 2, body = "b", at = 2)
        harness.part(reference = 3, index = 0, total = 2, body = "c", at = 3)
        assertEquals(setOf(2, 3),
            harness.state.pending.keys.map { it.reference }.toSet())
    }

    @Test
    fun pendingEvictsOldestByMonotonicActivityNotWallUnderBackwardJump() {
        // #609: a backward wall-clock jump between two pending messages must not
        // reorder which pending is evicted first. Eviction follows monotonic
        // activity (lastElapsedAt); wall lastReceivedAt is display-only, so the
        // wall-oldest message (reference 2, received while the wall read 900)
        // survives and the monotonic-oldest (reference 1) is evicted first.
        val config = InboundConfig(maxPendingMessagesPerSubscription = 2)
        var state = InboundAssembly.initial(config)
        fun submit(reference: Int, wallNow: Long, elapsedNow: Long) {
            val part = IncomingPart(1, "+100", reference, 0, 2, "x",
                wallNow, elapsedNow)
            state = InboundAssembly.onPart(state, part, wallNow, elapsedNow).state
        }
        submit(1, wallNow = 1000, elapsedNow = 100) // monotonic-oldest
        submit(2, wallNow = 900, elapsedNow = 200) // wall-oldest (backward jump)
        submit(3, wallNow = 950, elapsedNow = 300)
        assertEquals(setOf(2, 3),
            state.pending.keys.map { it.reference }.toSet())
    }

    @Test
    fun simSubscriptionCapsAreSeparate() {
        val harness = InboundHarness(config = InboundConfig(
            maxPendingMessagesPerSubscription = 1))
        harness.part(subscription = 2, reference = 1, index = 0, total = 2,
            body = "keep", at = 0)
        for (reference in 0 until 10) {
            harness.part(subscription = 1, reference = reference, index = 0,
                total = 2, body = "flood", at = reference + 1L)
        }
        assertTrue(harness.state.pending.containsKey(MessageKey(2, "+100", 1)))
        assertEquals(1,
            harness.state.pending.keys.count { it.subscriptionId == 1 })
    }

    @Test
    fun completedCapIsPerSubscription() {
        val harness = InboundHarness(config = InboundConfig(
            maxCompletedPerSubscription = 1))
        harness.part(subscription = 2, reference = 1, index = 0, total = 1,
            body = "keep", at = 0)
        harness.part(subscription = 1, reference = 1, index = 0, total = 1,
            body = "a", at = 1)
        harness.part(subscription = 1, reference = 2, index = 0, total = 1,
            body = "b", at = 2)
        assertTrue(harness.state.completed.containsKey(MessageKey(2, "+100", 1)))
        assertEquals(1,
            harness.state.completed.keys.count { it.subscriptionId == 1 })
    }

    @Test
    fun restartDoesNotSaveTheSameMessageTwice() {
        val store = InMemorySmsStore()
        var now = 0L
        val first = PersistentInboundAssembler(store, clock = { now })
        first.submit(IncomingPart(1, "+100", 8, 0, 2, "A", 0))
        first.submit(IncomingPart(1, "+100", 8, 1, 2, "B", 1))
        assertEquals(1, store.count())
        now = 10
        val restarted = PersistentInboundAssembler(store, clock = { now })
        val replay0 = restarted.submit(IncomingPart(1, "+100", 8, 0, 2, "A", 2))
        val replay1 = restarted.submit(IncomingPart(1, "+100", 8, 1, 2, "B", 3))
        assertEquals(PartOutcome.DUPLICATE, replay0.outcome)
        assertEquals(PartOutcome.DUPLICATE, replay1.outcome)
        assertEquals(1, store.count())
    }

    @Test
    fun restartAllowsReusedReferenceAfterTtlAndKeepsOldRow() {
        val store = InMemorySmsStore()
        var now = 0L
        PersistentInboundAssembler(store, clock = { now })
            .submit(IncomingPart(1, "+100", 9, 0, 1, "old", 0))
        assertEquals(1, store.count())
        now = 400 * day
        val restarted = PersistentInboundAssembler(store, clock = { now })
        val result = restarted.submit(IncomingPart(1, "+100", 9, 0, 1,
            "new", 400 * day))
        assertEquals(PartOutcome.ACCEPTED, result.outcome)
        assertEquals(2, store.count())
        assertEquals(listOf("old", "new"), store.rows.map { it.body })
    }

    @Test
    fun markerPruningNeverDeletesInboxRows() {
        val store = InMemorySmsStore()
        var now = 0L
        PersistentInboundAssembler(store, clock = { now })
            .submit(IncomingPart(1, "+100", 9, 0, 1, "m", 0))
        now = 400 * day
        PersistentInboundAssembler(store, clock = { now })
        assertEquals(1, store.count())
        assertEquals(0, store.completedMarkers(0).size)
    }

    @Test
    fun persistentAssemblerSavesAndDecidesAlertOnce() {
        val store = InMemorySmsStore()
        var now = 0L
        val assembler = PersistentInboundAssembler(store, clock = { now })
        val result = assembler.submit(IncomingPart(1, "+100", 12, 0, 1, "hi", 0))
        val message = result.assembled!!
        assertEquals(1, store.count())
        assertTrue(assembler.decideAlert(message, 10))
        assertFalse(assembler.decideAlert(message, 11))
        assertEquals(1, store.count())
    }

    @Test
    fun roleLossBeforeSubmitPersistsNothing() {
        val store = InMemorySmsStore()
        val assembler = PersistentInboundAssembler(store, clock = { 0L })
        assembler.roleLost()
        val result = assembler.submit(IncomingPart(1, "+100", 13, 0, 1, "hi", 0))
        assertEquals(PartOutcome.ABORTED, result.outcome)
        assertEquals(0, store.count())
    }

    @Test
    fun cancelAlertWithdrawsThePersistedDecision() {
        val store = InMemorySmsStore()
        val assembler = PersistentInboundAssembler(store, clock = { 0L })
        val message = assembler
            .submit(IncomingPart(1, "+100", 14, 0, 1, "hi", 0)).assembled!!
        assertTrue(assembler.decideAlert(message, 10))
        assertTrue(assembler.cancelAlert(message))
        assertTrue(assembler.decideAlert(message, 11))
        assertEquals(1, store.count())
    }
}
