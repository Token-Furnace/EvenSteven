package org.evensteven.smsinbound

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertThrows
import org.evensteven.smspersistence.CompletedMarker
import org.evensteven.smspersistence.SmsStore
import org.evensteven.smspersistence.StoredMessage

/** work599: the pending multipart journal survives a restart. */
class PendingJournalTest {

    @Test
    fun pendingPartsSurviveRestart() {
        val journal = InMemoryPendingJournal()
        var now = 0L
        val first = JournaledInboundAssembler(journal, clock = { now })
        first.submit(IncomingPart(1, "+100", 20, 0, 2, "A", 0))
        assertTrue(first.saved().isEmpty())
        // restart: a new assembler over the same journal
        now = 1
        val second = JournaledInboundAssembler(journal, clock = { now })
        val result = second.submit(IncomingPart(1, "+100", 20, 1, 2, "B", 1))
        assertEquals("AB", result.assembled?.body)
    }

    @Test
    fun completedPendingIsClearedFromTheJournal() {
        val journal = InMemoryPendingJournal()
        val assembler = JournaledInboundAssembler(journal, clock = { 0L })
        assembler.submit(IncomingPart(1, "+100", 21, 0, 1, "x", 0))
        assertTrue(journal.pending().isEmpty())
    }

    @Test
    fun roleLossClearsThePendingJournal() {
        val journal = InMemoryPendingJournal()
        val assembler = JournaledInboundAssembler(journal, clock = { 0L })
        assembler.submit(IncomingPart(1, "+100", 22, 0, 2, "A", 0))
        assertEquals(1, journal.pending().size)
        assembler.roleLost()
        assertTrue(journal.pending().isEmpty())
    }

    @Test
    fun restoredPendingStillExpiresByAge() {
        val journal = InMemoryPendingJournal()
        var now = 0L
        JournaledInboundAssembler(journal, clock = { now })
            .submit(IncomingPart(1, "+100", 23, 0, 2, "OLD", 0))
        now = 365 * 24 * 60 * 60 * 1000L
        val restarted = JournaledInboundAssembler(journal, clock = { now })
        val result = restarted.submit(IncomingPart(1, "+100", 23, 1, 2,
            "NEW", now))
        assertNull(result.assembled)
        assertEquals(mapOf(1 to "NEW"),
            journal.pending()[MessageKey(1, "+100", 23)]?.parts)
    }

    @Test
    fun pendingToStringNeverLogsBodies() {
        val pending = PendingMessage(MessageKey(1, "+100", 30), 2,
            mapOf(0 to "secret-body"), firstReceivedAt = 0, lastReceivedAt = 1)
        assertFalse(pending.toString().contains("secret-body"))
        assertTrue(pending.toString().contains("receivedParts=1"))
    }

    @Test
    fun journalFailureDoesNotAdoptThePart() {
        val store = InMemorySmsStore()
        val journal = FailingPendingJournal()
        val assembler = PersistentInboundAssembler(store, clock = { 0L },
            journal = journal)
        journal.failNextRecord = true
        try {
            assembler.submit(IncomingPart(1, "+100", 60, 0, 2, "A", 0))
            throw AssertionError("expected the journal failure")
        } catch (expected: IllegalStateException) {
            // the database rolled back
        }
        assertTrue(journal.pending().isEmpty())
        // The part was not adopted: part 1 alone cannot complete.
        val result = assembler.submit(IncomingPart(1, "+100", 60, 1, 2, "B", 1))
        assertNull(result.assembled)
        assertEquals(0, store.count())
    }

    @Test
    fun roleLossCleanupFailureIsRetried() {
        val store = InMemorySmsStore()
        val journal = FailingPendingJournal()
        val assembler = PersistentInboundAssembler(store, clock = { 0L },
            journal = journal)
        assembler.submit(IncomingPart(1, "+100", 61, 0, 2, "A", 0))
        journal.failNextClearAll = true
        assertFalse(assembler.roleLost())
        journal.failNextClearAll = true
        assertEquals(PartOutcome.ABORTED, assembler.submit(
            IncomingPart(1, "+100", 61, 1, 2, "B", 1)).outcome)
        assertEquals(1, journal.pending().size)
        // The retry clears the durable pending before doing any work.
        val result = assembler.submit(IncomingPart(1, "+100", 61, 1, 2, "B", 1))
        assertEquals(PartOutcome.ABORTED, result.outcome)
        assertTrue(journal.pending().isEmpty())
    }

    @Test
    fun competingStaleAssemblerDoesNotDuplicate() {
        val store = InMemorySmsStore()
        val journal = InMemoryPendingJournal()
        val first = PersistentInboundAssembler(store, clock = { 0L },
            journal = journal)
        first.submit(IncomingPart(1, "+100", 62, 0, 2, "A", 0))
        // A second owner restores the same pending parts.
        val stale = PersistentInboundAssembler(store, clock = { 0L },
            journal = journal)
        first.submit(IncomingPart(1, "+100", 62, 1, 2, "B", 1))
        assertEquals(1, store.count())
        stale.submit(IncomingPart(1, "+100", 62, 1, 2, "B", 1))
        assertEquals(1, store.count()) // unique inbox key, no duplicate
        assertEquals(1, store.completedMarkers(0).size)
        // No false second notification for the same saved message.
        val saved = first.saved().single()
        assertTrue(first.decideAlert(saved, 10))
        assertFalse(stale.decideAlert(saved, 11))
    }


    @Test
    fun clearAllDropsEveryPendingMessage() {
        val journal = InMemoryPendingJournal()
        val assembler = JournaledInboundAssembler(journal, clock = { 0L })
        assembler.submit(IncomingPart(1, "+100", 31, 0, 2, "A", 0))
        assembler.submit(IncomingPart(2, "+200", 32, 0, 2, "B", 0))
        assertEquals(2, journal.pending().size)
        journal.clearAll()
        assertTrue(journal.pending().isEmpty())
    }

    @Test
    fun persistentAssemblerRestoresPendingFromTheJournal() {
        val store = InMemorySmsStore()
        val journal = InMemoryPendingJournal()
        var now = 0L
        PersistentInboundAssembler(store, clock = { now }, journal = journal)
            .submit(IncomingPart(1, "+100", 33, 0, 2, "A", 0))
        assertEquals(1, journal.pending().size)
        now = 1
        val restarted = PersistentInboundAssembler(store, clock = { now },
            journal = journal)
        val result = restarted.submit(IncomingPart(1, "+100", 33, 1, 2, "B", 1))
        assertEquals("AB", result.assembled?.body)
        assertEquals(1, store.count())
        assertTrue(journal.pending().isEmpty())
    }

    @Test
    fun persistentAssemblerRoleLossClearsTheJournal() {
        val store = InMemorySmsStore()
        val journal = InMemoryPendingJournal()
        val assembler = PersistentInboundAssembler(store, clock = { 0L },
            journal = journal)
        assembler.submit(IncomingPart(1, "+100", 34, 0, 2, "A", 0))
        assembler.roleLost()
        assertTrue(journal.pending().isEmpty())
    }


    @Test
    fun reconcileCompletesAProviderCommittedMessage() {
        val store = InMemorySmsStore()
        val journal = InMemoryPendingJournal()
        // The crash window: the provider committed, SQLite did not.
        journal.record(PendingMessage(MessageKey(1, "+100", 40), 2,
            mapOf(0 to "A", 1 to "B"), firstReceivedAt = 0, lastReceivedAt = 1))
        val assembler = PersistentInboundAssembler(store, clock = { 5L },
            journal = journal)
        val reconciled = assembler.reconcile { 9L }
        assertEquals(listOf(MessageKey(1, "+100", 40)), reconciled)
        assertEquals(1, store.count())
        assertEquals(9L, store.rows.single().providerId)
        assertTrue(journal.pending().isEmpty())
        // restart: nothing left to reconcile, no duplicate row
        val restarted = PersistentInboundAssembler(store, clock = { 6L },
            journal = journal)
        assertTrue(restarted.reconcile { 9L }.isEmpty())
        assertEquals(1, store.count())
    }

    @Test
    fun reconcileKeepsPendingOnRoleLoss() {
        val store = InMemorySmsStore()
        val journal = InMemoryPendingJournal()
        journal.record(PendingMessage(MessageKey(1, "+100", 41), 1,
            mapOf(0 to "A"), firstReceivedAt = 0, lastReceivedAt = 0))
        val assembler = PersistentInboundAssembler(store, clock = { 0L },
            journal = journal)
        val reconciled = assembler.reconcile {
            throw SecurityException("role lost")
        }
        assertTrue(reconciled.isEmpty())
        assertEquals(0, store.count())
        assertEquals(1, journal.pending().size)
    }

    @Test
    fun reconcileIgnoresIncompleteMessages() {
        val store = InMemorySmsStore()
        val journal = InMemoryPendingJournal()
        journal.record(PendingMessage(MessageKey(1, "+100", 42), 2,
            mapOf(0 to "A"), firstReceivedAt = 0, lastReceivedAt = 0))
        val assembler = PersistentInboundAssembler(store, clock = { 0L },
            journal = journal)
        assertTrue(assembler.reconcile { 9L }.isEmpty())
        assertEquals(0, store.count())
        assertEquals(1, journal.pending().size)
    }

    @Test
    fun failedFinalInsertLeavesLastPartRetryable() {
        val backing = InMemorySmsStore()
        val store = object : SmsStore by backing {
            var reject = true
            override fun saveAssembled(message: StoredMessage, marker: CompletedMarker) =
                if (reject) error("simulated rollback") else backing.saveAssembled(message, marker)
        }
        val journal = InMemoryPendingJournal()
        val assembler = PersistentInboundAssembler(store, journal = journal)
        assembler.submit(IncomingPart(1, "+100", 35, 0, 2, "A", 0))
        val last = IncomingPart(1, "+100", 35, 1, 2, "B", 0)
        assertThrows(IllegalStateException::class.java) { assembler.submit(last) }
        assertTrue(assembler.saved().isEmpty())
        assertEquals(1, journal.pending().size)
        store.reject = false
        assertEquals("AB", assembler.submit(last).assembled?.body)
        assertNull(assembler.submit(last).assembled)
        assertTrue(journal.pending().isEmpty())
    }

    @Test
    fun pendingDiagnosticDoesNotExposeSender() {
        val item = PendingMessage(MessageKey(1, "+15555550123", 9), 2, mapOf(0 to "A"), 0, 1)
        assertFalse(item.toString().contains("15555550123"))
    }
}

/** Journal that can fail the next record or clearAll, like a DB rollback. */
private class FailingPendingJournal(
    private val delegate: InMemoryPendingJournal = InMemoryPendingJournal(),
) : PendingJournal {
    var failNextRecord = false
    var failNextClearAll = false

    override fun pending(): Map<MessageKey, PendingMessage> = delegate.pending()

    override fun record(message: PendingMessage) {
        if (failNextRecord) {
            failNextRecord = false
            throw IllegalStateException("disk full")
        }
        delegate.record(message)
    }

    override fun clear(key: MessageKey) = delegate.clear(key)

    override fun clearAll() {
        if (failNextClearAll) {
            failNextClearAll = false
            throw IllegalStateException("disk full")
        }
        delegate.clearAll()
    }
}
