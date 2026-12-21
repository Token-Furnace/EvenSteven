package org.evensteven.smsinbound

import org.evensteven.smspersistence.SmsSchema
import org.evensteven.smspersistence.SqlDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SqlitePendingJournalTest {
    private val database = PendingSqlDatabase()
    private val journal = SqlitePendingJournal(database)

    private fun pending(reference: Int = 1, parts: Map<Int, String> = mapOf(0 to "A")) =
        PendingMessage(MessageKey(1, "+100", reference), totalParts = 2,
            parts = parts, firstReceivedAt = 0, lastReceivedAt = 1)

    @Test
    fun recordsAndRestoresAcrossJournalInstances() {
        journal.record(pending(parts = mapOf(0 to "A", 1 to "B")))
        // process death: a new journal over the same durable database
        val reopened = SqlitePendingJournal(database)
        val restored = reopened.pending().values.single()
        assertEquals(mapOf(0 to "A", 1 to "B"), restored.parts)
        assertEquals(2, restored.totalParts)
    }

    @Test
    fun recordReplacesTheWholeMessage() {
        journal.record(pending(parts = mapOf(0 to "A", 1 to "B")))
        journal.record(pending(parts = mapOf(0 to "A")))
        assertEquals(mapOf(0 to "A"), journal.pending().values.single().parts)
    }

    @Test
    fun clearRemovesOnlyThatKey() {
        journal.record(pending(reference = 1))
        journal.record(pending(reference = 2))
        journal.clear(MessageKey(1, "+100", 1))
        assertEquals(setOf(2), journal.pending().keys.map { it.reference }.toSet())
    }

    @Test
    fun clearAllRemovesEverything() {
        journal.record(pending(reference = 1))
        journal.record(pending(reference = 2))
        journal.clearAll()
        assertTrue(journal.pending().isEmpty())
    }

    @Test
    fun failedRecordIsRolledBack() {
        journal.record(pending(parts = mapOf(0 to "A")))
        database.failNextRecord = true
        val failed = runCatching {
            journal.record(pending(parts = mapOf(0 to "B", 1 to "C")))
        }.isFailure
        assertTrue(failed)
        // no partial write: the previous message is intact
        assertEquals(mapOf(0 to "A"), journal.pending().values.single().parts)
    }
}

/** Minimal SQL surface for the pending_part statements. */
private class PendingSqlDatabase : SqlDatabase {
    private val entries =
        linkedMapOf<Triple<Int, String, Int>, MutableMap<Int, Map<String, Any?>>>()
    var failNextRecord = false

    override fun execute(sql: String, args: List<Any?>): Int = when (sql.trim()) {
        SmsSchema.CREATE_PENDING.trim() -> 0
        SmsSchema.PENDING_CLEAR.trim() -> {
            val key = Triple(args[0] as Int, args[1] as String, args[2] as Int)
            if (entries.remove(key) != null) 1 else 0
        }
        SmsSchema.PENDING_CLEAR_ALL.trim() -> {
            val removed = entries.size
            entries.clear()
            removed
        }
        SmsSchema.PENDING_RECORD.trim() -> {
            if (failNextRecord) {
                failNextRecord = false
                throw IllegalStateException("disk full")
            }
            val key = Triple(args[0] as Int, args[1] as String, args[2] as Int)
            entries.getOrPut(key) { linkedMapOf() }[args[3] as Int] = mapOf(
                "part_index" to args[3],
                "total_parts" to args[4],
                "body" to args[5],
                "first_received_at" to args[6],
                "last_received_at" to args[7],
                "conflicted" to args[8],
                "generation" to args[9])
            1
        }
        else -> error("unsupported SQL: $sql")
    }

    override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> =
        when (sql.trim()) {
            SmsSchema.PENDING_COLUMNS -> listOf(mapOf("name" to "generation"))
            SmsSchema.SELECT_PENDING.trim() -> entries.flatMap { (key, parts) ->
                parts.values.map { part ->
                    mapOf(
                        "subscription_id" to key.first,
                        "sender" to key.second,
                        "reference" to key.third,
                    ) + part
                }
            }
                // Dual-maintained with SELECT_PENDING: identity-key order
                // (subscription_id, sender, reference, part_index) PRIMARY,
                // clock-immune (#609); first_received_at display-only.
                .sortedWith(compareBy(
                    { it["subscription_id"] as Int },
                    { it["sender"] as String },
                    { it["reference"] as Int },
                    { it["part_index"] as Int }))
            else -> error("unsupported SQL: $sql")
        }

    override fun <T> transaction(block: () -> T): T {
        val snapshot = entries.mapValues { it.value.toMutableMap() }
        return try {
            block()
        } catch (error: Throwable) {
            entries.clear()
            entries.putAll(snapshot)
            throw error
        }
    }
}
