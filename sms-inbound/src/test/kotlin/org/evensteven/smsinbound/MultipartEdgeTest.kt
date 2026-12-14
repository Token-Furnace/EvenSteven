package org.evensteven.smsinbound

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * work708: duplicate delivery and multipart handling across subscription
 * changes, reordered or missing segments and process recreation.
 */
class MultipartEdgeTest {

    @Test
    fun changedTotalOnARetransmittedSegmentConflicts() {
        val harness = InboundHarness()
        harness.part(reference = 1, index = 0, total = 2, body = "A", at = 0)
        assertEquals(PartOutcome.CONFLICT,
            harness.part(reference = 1, index = 0, total = 3, body = "A", at = 1)
                .outcome)
        val result = harness.part(reference = 1, index = 1, total = 3,
            body = "B", at = 2)
        assertNull(result.assembled)
        assertTrue(harness.state.saved.isEmpty())
    }

    @Test
    fun reorderedSegmentsAssembleInIndexOrder() {
        val harness = InboundHarness()
        harness.part(reference = 2, index = 2, total = 3, body = "C")
        harness.part(reference = 2, index = 0, total = 3, body = "A")
        val result = harness.part(reference = 2, index = 1, total = 3, body = "B")
        assertEquals("ABC", result.assembled?.body)
    }

    @Test
    fun missingSegmentNeverCompletes() {
        val harness = InboundHarness()
        harness.part(reference = 3, index = 0, total = 3, body = "A")
        val result = harness.part(reference = 3, index = 2, total = 3, body = "C")
        assertNull(result.assembled)
        assertTrue(harness.state.saved.isEmpty())
    }

    @Test
    fun identicalDuplicateIsIgnored() {
        val harness = InboundHarness()
        harness.part(reference = 4, index = 0, total = 2, body = "A")
        assertEquals(PartOutcome.DUPLICATE,
            harness.part(reference = 4, index = 0, total = 2, body = "A").outcome)
        val result = harness.part(reference = 4, index = 1, total = 2, body = "B")
        assertEquals("AB", result.assembled?.body)
    }

    @Test
    fun subscriptionChangeDoesNotMixMessages() {
        val harness = InboundHarness()
        harness.part(subscription = 1, reference = 5, index = 0, total = 2,
            body = "A")
        val result = harness.part(subscription = 2, reference = 5, index = 1,
            total = 2, body = "B")
        assertNull(result.assembled)
        assertTrue(harness.state.saved.isEmpty())
        assertEquals(2, harness.state.pending.size)
    }

    @Test
    fun processRecreationContinuesFromTheJournal() {
        val store = InMemorySmsStore()
        val journal = InMemoryPendingJournal()
        var now = 0L
        PersistentInboundAssembler(store, clock = { now }, journal = journal)
            .submit(IncomingPart(1, "+100", 6, 0, 2, "A", 0))
        now = 1
        val recreated = PersistentInboundAssembler(store, clock = { now },
            journal = journal)
        val result = recreated.submit(IncomingPart(1, "+100", 6, 1, 2, "B", 1))
        assertEquals("AB", result.assembled?.body)
        assertEquals(1, store.count())
        assertEquals(1, store.completedMarkers(0).size)
    }
}
