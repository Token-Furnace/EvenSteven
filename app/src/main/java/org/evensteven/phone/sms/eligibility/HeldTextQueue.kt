package org.evensteven.phone.sms.eligibility

import org.evensteven.smspersistence.SqlDatabase

/**
 * Texts Android's store did not take, kept until the user discards them or a
 * retry stores them. Reads are capped.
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

    /** Which delivery a row belongs to, so a redelivery or a later start finds it again. */
    private const val KEYS = "CREATE TABLE IF NOT EXISTS held_text_key (delivery TEXT PRIMARY KEY, held_id INTEGER NOT NULL)"

    fun schema(sql: SqlDatabase) {
        sql.execute(TABLE)
        sql.execute(KEYS)
    }

    /** The wire identity, else a digest: a discarded key is kept for good, sender and words are not. */
    fun keyOf(complete: IntakeOutcome.Complete): String = complete.wireIdentity?.takeIf { it.isNotEmpty() }
        ?: with(complete.message) {
            val text = "${key.subscriptionId}|${key.sender}|${key.reference}|$completedAt|$body"
            "unkeyed:" + java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

    /** The row id of this delivery's text, new or already there; null when it could not be kept. */
    fun enqueue(
        sql: SqlDatabase,
        key: String,
        subscriptionId: Int,
        sender: String,
        reference: Int,
        body: String,
        receivedAt: Long,
        reason: String,
    ): Long? = try {
        sql.transaction {
            idFor(sql, key) ?: run {
                sql.execute(
                    "INSERT INTO held_text (subscription_id, sender, reference, body, received_at, reason, created_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    listOf(subscriptionId, sender, reference, body, receivedAt, reason, System.currentTimeMillis()),
                )
                val id = (sql.query("SELECT MAX(id) AS id FROM held_text").single().getValue("id") as Number).toLong()
                sql.execute("INSERT OR REPLACE INTO held_text_key (delivery, held_id) VALUES (?, ?)", listOf(key, id))
                id
            }
        }
    } catch (_: RuntimeException) {
        null
    }

    fun idFor(sql: SqlDatabase, key: String): Long? = sql.query(
        "SELECT h.id AS id FROM held_text h JOIN held_text_key k ON k.held_id = h.id WHERE k.delivery = ?",
        listOf(key),
    ).firstOrNull()?.let { (it.getValue("id") as Number).toLong() }

    fun keyFor(sql: SqlDatabase, id: Long): String? = sql.query(
        "SELECT delivery FROM held_text_key WHERE held_id = ?", listOf(id),
    ).firstOrNull()?.get("delivery") as String?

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
        sql.execute("DELETE FROM held_text WHERE id = ?", listOf(id))
        sql.execute("DELETE FROM held_text_key WHERE held_id = ?", listOf(id))
    }

    fun isKept(sql: SqlDatabase, id: Long): Boolean =
        sql.query("SELECT id FROM held_text WHERE id = ?", listOf(id)).isNotEmpty()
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
