package org.evensteven.smsinbound

import java.util.Random
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InboundSmsAssemblyTest {

    @Test
    fun inOrderPartsAssembleAndNotify() {
        val harness = InboundHarness()
        harness.part(index = 0, body = "01")
        assertTrue(harness.notifications.isEmpty())
        val result = harness.part(index = 1, body = "23")
        assertEquals(PartOutcome.ACCEPTED, result.outcome)
        assertEquals("0123", result.assembled?.body)
        assertEquals(1, harness.notifications.size)
    }

    @Test
    fun outOfOrderPartsAssembleInIndexOrder() {
        val harness = InboundHarness()
        harness.part(index = 2, total = 3, body = "C")
        harness.part(index = 0, total = 3, body = "A")
        val result = harness.part(index = 1, total = 3, body = "B")
        assertEquals("ABC", result.assembled?.body)
    }

    @Test
    fun duplicatePartIsIgnored() {
        val harness = InboundHarness()
        harness.part(index = 0, body = "A")
        val duplicate = harness.part(index = 0, body = "A")
        assertEquals(PartOutcome.DUPLICATE, duplicate.outcome)
        val result = harness.part(index = 1, body = "B")
        assertEquals("AB", result.assembled?.body)
        assertEquals(1, harness.notifications.size)
    }

    @Test
    fun conflictingDuplicatePoisonsTheMessage() {
        val harness = InboundHarness()
        harness.part(index = 0, body = "A")
        assertEquals(PartOutcome.CONFLICT,
            harness.part(index = 0, body = "X").outcome)
        val result = harness.part(index = 1, body = "B")
        assertNull(result.assembled)
        assertTrue(harness.state.saved.isEmpty())
        assertTrue(harness.notifications.isEmpty())
    }

    @Test
    fun totalPartsChangeConflicts() {
        val harness = InboundHarness()
        harness.part(index = 0, total = 2, body = "A")
        assertEquals(PartOutcome.CONFLICT,
            harness.part(index = 1, total = 3, body = "B").outcome)
    }

    @Test
    fun incompleteMessageNeverNotifies() {
        val harness = InboundHarness()
        harness.part(index = 0, total = 3, body = "A")
        harness.part(index = 2, total = 3, body = "C")
        assertTrue(harness.notifications.isEmpty())
        assertTrue(harness.state.saved.isEmpty())
    }

    @Test
    fun exactRetentionByCount() {
        val harness = InboundHarness(retentionCount = 2)
        for (reference in 0 until 4) {
            harness.part(reference = reference, index = 0, total = 1,
                body = "m$reference")
        }
        assertEquals(listOf("m2", "m3"), harness.state.saved.map { it.body })
    }

    @Test
    fun exactRetentionByBytes() {
        // each body is 10 bytes; keep at most 25 bytes -> exactly 2 newest
        val harness = InboundHarness(retentionCount = 50, retentionBytes = 25)
        for (reference in 0 until 4) {
            harness.part(reference = reference, index = 0, total = 1,
                body = "0123456789")
        }
        assertEquals(2, harness.state.saved.size)
    }

    @Test
    fun oversizedMessageIsEvicted() {
        val harness = InboundHarness(retentionCount = 50, retentionBytes = 5)
        val result = harness.part(index = 0, total = 1, body = "0123456789")
        assertTrue(harness.state.saved.isEmpty())
        // saved-only notifications: an evicted message must not notify
        assertNull(result.notified)
        assertTrue(harness.notifications.isEmpty())
    }

    @Test
    fun negativeRetentionLimitsAreRejected() {
        for ((count, bytes) in listOf(-1 to 1024, 1 to -1)) {
            try {
                InboundAssembly.retain(emptyList(), count, bytes)
                throw AssertionError("expected IllegalArgumentException")
            } catch (expected: IllegalArgumentException) {
                // expected: no infinite loop
            }
        }
    }

    @Test
    fun roleLossDiscardsPendingAndKeepsSaved() {
        val harness = InboundHarness()
        harness.part(reference = 1, index = 0, total = 1, body = "saved")
        harness.part(reference = 2, index = 0, total = 2, body = "pending")
        harness.roleLost()
        assertEquals(listOf("saved"), harness.state.saved.map { it.body })
        assertTrue(harness.state.pending.isEmpty())
    }

    @Test
    fun roleLossBlocksFurtherParts() {
        val harness = InboundHarness()
        harness.roleLost()
        val result = harness.part(index = 0, total = 1, body = "late")
        assertEquals(PartOutcome.ABORTED, result.outcome)
        assertTrue(harness.state.saved.isEmpty())
    }

    @Test
    fun contactLookupNamesTheSavedMessage() {
        val harness = InboundHarness()
        val result = harness.part(index = 0, total = 1, body = "hi",
            lookup = { sender -> "Alice ($sender)" })
        assertEquals("Alice (+100)", result.notified?.displayName)
    }

    @Test
    fun contactLookupFailureDoesNotDropTheMessage() {
        val harness = InboundHarness()
        val result = harness.part(index = 0, total = 1, body = "hi",
            lookup = { throw IllegalStateException("contacts unavailable") })
        assertNotNull(result.assembled)
        assertNull(result.notified?.displayName)
        assertEquals(1, harness.state.saved.size)
    }

    @Test
    fun replayedMultipartIsNotSavedTwice() {
        val harness = InboundHarness()
        harness.part(index = 0, body = "A")
        harness.part(index = 1, body = "B")
        assertEquals(1, harness.state.saved.size)
        assertEquals(PartOutcome.DUPLICATE, harness.part(index = 0, body = "A").outcome)
        assertEquals(PartOutcome.DUPLICATE, harness.part(index = 1, body = "B").outcome)
        assertEquals(1, harness.state.saved.size)
        assertEquals(1, harness.notifications.size)
    }

    @Test
    fun invalidPartsAreRejected() {
        val harness = InboundHarness()
        assertEquals(PartOutcome.INVALID,
            harness.part(sender = " ", index = 0, total = 1).outcome)
        assertEquals(PartOutcome.INVALID,
            harness.part(index = 2, total = 2).outcome)
        assertEquals(PartOutcome.INVALID,
            harness.part(index = 0, total = 0).outcome)
    }

    @Test
    fun separateReferencesDoNotMix() {
        val harness = InboundHarness()
        harness.part(reference = 1, index = 0, total = 2, body = "A")
        harness.part(reference = 2, index = 1, total = 2, body = "B")
        assertEquals(0, harness.state.saved.size)
    }

    @Test
    fun separateSubscriptionsDoNotMix() {
        val harness = InboundHarness()
        harness.part(subscription = 1, index = 0, total = 2, body = "A")
        harness.part(subscription = 2, index = 1, total = 2, body = "B")
        assertEquals(0, harness.state.saved.size)
    }

    @Test
    fun concurrentPartsAssembleExactlyOnce() {
        val assembler = InboundAssembler(retentionCount = 1000,
            retentionBytes = 1_000_000)
        val parts = (0 until 40).flatMap { reference ->
            (0 until 3).map { index ->
                IncomingPart(1, "+100", reference, index, 3, "[$reference:$index]",
                    reference * 10L + index)
            }
        }.shuffled(Random(7))
        val threads = (0 until 4).map {
            thread { parts.forEach { part -> assembler.submit(part) } }
        }
        threads.forEach { it.join() }
        val saved = assembler.saved()
        assertEquals(40, saved.size)
        assertEquals((0 until 40).map { "[$it:0][$it:1][$it:2]" }.toSet(),
            saved.map { it.body }.toSet())
    }
}
