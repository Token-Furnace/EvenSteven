package org.evensteven.smsinbound

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CompletionJournalTest {
    private val store = InMemorySmsStore()
    private val journal = InMemoryPendingJournal()
    private var now = 1L
    private val first = IncomingPart(1, "+100", 1, 0, 2, "A", now)
    private val single = IncomingPart(1, "+100", 2, 0, 1, "B", 2L)
    private val capped = InboundConfig(maxPendingMessagesPerSubscription = 1)

    @Test
    fun singlePartCompletionCannotResurrectEvictedPartsOnRestart() {
        val assembler = PersistentInboundAssembler(store, capped, { now }, journal)
        assembler.submit(first)
        now = 2L
        assertEquals("B", assembler.submit(single).assembled?.body)
        assertTrue(journal.pending().isEmpty())

        now = 3L
        val restarted = PersistentInboundAssembler(store, capped, { now }, journal)
        val result = restarted.submit(first.copy(partIndex = 1, body = "Z", receivedAt = now))
        assertNull(result.assembled)
        assertNull(result.notified)
        assertEquals(listOf("B"), store.rows.map { it.body })
    }

    @Test
    fun completionDiscardsExpiredPartsButKeepsFreshPartsAtTtlBoundary() {
        val config = InboundConfig(partTtlMillis = 2L)
        val assembler = PersistentInboundAssembler(store, config, { now }, journal)
        assembler.submit(first)
        now = 2L
        val fresh = first.copy(subscriptionId = 2, receivedAt = now)
        assembler.submit(fresh)
        now = 4L
        assembler.submit(single.copy(receivedAt = now))
        assertEquals(setOf(MessageKey(2, "+100", 1)), journal.pending().keys)

        val restarted = PersistentInboundAssembler(store, config, { now }, journal)
        val last = fresh.copy(partIndex = 1, body = "Z", receivedAt = now)
        assertEquals("AZ", restarted.submit(last).assembled?.body)
    }

    @Test
    fun evictionSurvivesFailureClearingCompletedKeyAfterCommit() {
        val failing = object : PendingJournal by journal {
            override fun clear(key: MessageKey) {
                if (key.reference == single.reference) error("interrupted cleanup")
                journal.clear(key)
            }
        }
        val assembler = PersistentInboundAssembler(store, capped, { now }, failing)
        assembler.submit(first)
        now = 2L
        assertThrows(IllegalStateException::class.java) { assembler.submit(single) }
        assertEquals(listOf("B"), store.rows.map { it.body })

        now = 3L
        val restarted = PersistentInboundAssembler(store, capped, { now }, journal)
        assertEquals(PartOutcome.DUPLICATE, restarted.submit(single).outcome)
        assertNull(restarted.submit(first.copy(partIndex = 1, receivedAt = now)).assembled)
    }
}
