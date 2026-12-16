package org.evensteven.smsinbound

import java.sql.DriverManager
import org.evensteven.smspersistence.JdbcSqlDatabase
import org.evensteven.smspersistence.SqliteSmsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InboundReplayTest {
    private val first = IncomingPart(1, "+100", 1, 0, 1, "A", 10)

    @Test
    fun evictionDoesNotMakeAnOldDeliveryNew() {
        val store = InMemorySmsStore()
        var now = 100L
        val assembler = PersistentInboundAssembler(store,
            InboundConfig(maxCompletedPerSubscription = 1, retentionCount = 1), { now })
        assembler.submit(first)
        now++
        assembler.submit(first.copy(reference = 2, body = "B", receivedAt = 11))
        val original = store.rows.toList()
        now++
        val replay = assembler.submit(first)
        assertEquals(PartOutcome.DUPLICATE, replay.outcome)
        assertNull(replay.assembled)
        assertNull(replay.notified)
        assertEquals(original, store.rows)
        assertEquals("B", assembler.saved().single().body)
        assertEquals(100L, original.first().receivedAt)
        assertEquals(10L, original.first().generation)
    }

    @Test
    fun laterReceiptWithSameBodyAndReferenceSurvivesMarkerExpiry() {
        val store = InMemorySmsStore()
        var now = 100L
        val config = InboundConfig(completedTtlMillis = 5)
        PersistentInboundAssembler(store, config, { now }).submit(first)
        now += 6
        val restarted = PersistentInboundAssembler(store, config, { now })
        assertEquals(PartOutcome.ACCEPTED, restarted.submit(first.copy(receivedAt = 16)).outcome)
        assertEquals(listOf(10L, 16L), store.rows.map { it.generation })
    }

    @Test
    fun reorderedReplayAfterJournalRestartPreservesOriginalRow() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            val database = JdbcSqlDatabase(connection)
            val store = SqliteSmsStore(database)
            val config = InboundConfig(partTtlMillis = 5, completedTtlMillis = 5)
            var now = 100L
            fun open() = PersistentInboundAssembler(store, config, { now }, SqlitePendingJournal(database))
            val a = first.copy(totalParts = 2)
            val b = a.copy(partIndex = 1, body = "B", receivedAt = 11)
            open().submit(a)
            now++
            assertEquals("AB", open().submit(b).assembled?.body)
            val original = store.unread().single()
            assertEquals(10L, original.message.generation)
            now += 6
            val restarted = open()
            restarted.submit(b)
            now++
            assertEquals(PartOutcome.DUPLICATE, restarted.submit(a).outcome)
            assertEquals(listOf(original), store.unread())
            assertTrue(SqlitePendingJournal(database).pending().isEmpty())
        }
    }

    @Test
    fun legacyPendingRowSurvivesMigration() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            val database = JdbcSqlDatabase(connection)
            database.execute("""CREATE TABLE pending_part (
                subscription_id INTEGER, sender TEXT, reference INTEGER, part_index INTEGER,
                total_parts INTEGER, body TEXT, first_received_at INTEGER, last_received_at INTEGER,
                conflicted INTEGER, PRIMARY KEY (subscription_id, sender, reference, part_index))""")
            database.execute("INSERT INTO pending_part VALUES (1, '+100', 1, 0, 2, 'A', 100, 101, 0)")
            val pending = SqlitePendingJournal(database).pending().values.single()
            assertEquals(100L, pending.generation)
            assertEquals(101L, pending.lastReceivedAt)
            assertEquals(mapOf(0 to "A"), pending.parts)
            assertEquals(pending, SqlitePendingJournal(database).pending().values.single())
        }
    }
}
