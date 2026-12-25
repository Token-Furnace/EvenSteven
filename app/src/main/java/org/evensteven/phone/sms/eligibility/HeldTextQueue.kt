package org.evensteven.phone.sms.eligibility

import org.evensteven.smspersistence.SqlDatabase

/**
 * Durable fallback for a text whose only copy is a notification that could
 * not be posted: the body is kept in a reserved small queue and surfaced in
 * the app at next start, so "notifications denied/disabled" never silently
 * discards it. Bodies stay in the queue only until shown; the queue is
 * capped so a full storage cannot grow it unbounded.
 */
internal object HeldTextQueue {
    private const val TABLE = """
        CREATE TABLE IF NOT EXISTS held_text (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            subscription_id INTEGER NOT NULL,
            sender TEXT NOT NULL,
            reference INTEGER NOT NULL,
            body TEXT NOT NULL,
            received_at INTEGER NOT NULL,
            reason TEXT NOT NULL,
            created_at INTEGER NOT NULL
        )"""
    private const val MAX_ROWS = 500

    fun schema(sql: SqlDatabase) {
        sql.execute(TABLE)
    }

    /** True when the text was queued (a duplicate key updates nothing). */
    fun enqueue(
        sql: SqlDatabase,
        subscriptionId: Int,
        sender: String,
        reference: Int,
        body: String,
        receivedAt: Long,
        reason: String,
    ): Boolean = try {
        sql.execute(
            "INSERT OR IGNORE INTO held_text (subscription_id, sender, reference, body, received_at, reason, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            listOf(subscriptionId, sender, reference, body, receivedAt, reason, System.currentTimeMillis()),
        ) > 0
    } catch (_: RuntimeException) {
        false
    }

    fun rows(sql: SqlDatabase): List<HeldText> = try {
        sql.query(
            "SELECT id, subscription_id, sender, reference, body, received_at, reason FROM held_text ORDER BY id LIMIT ?",
            listOf(MAX_ROWS),
        ).map { row ->
            HeldText(
                id = (row.getValue("id") as Number).toLong(),
                subscriptionId = (row.getValue("subscription_id") as Number).toInt(),
                sender = row.getValue("sender") as String,
                reference = (row.getValue("reference") as Number).toInt(),
                body = row.getValue("body") as String,
                receivedAt = (row.getValue("received_at") as Number).toLong(),
                reason = row.getValue("reason") as String,
            )
        }
    } catch (_: RuntimeException) {
        emptyList()
    }

    fun remove(sql: SqlDatabase, id: Long) {
        runCatching { sql.execute("DELETE FROM held_text WHERE id = ?", listOf(id)) }
    }
}

data class HeldText(
    val id: Long,
    val subscriptionId: Int,
    val sender: String,
    val reference: Int,
    val body: String,
    val receivedAt: Long,
    val reason: String,
)
