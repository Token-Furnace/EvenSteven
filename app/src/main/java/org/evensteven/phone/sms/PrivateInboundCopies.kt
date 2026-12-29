package org.evensteven.phone.sms

import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.smspersistence.SqlDatabase

/** A received text as Android stores it; the same four fields the app wrote into the row. */
internal data class InboxText(val subscriptionId: Int, val sender: String, val body: String, val receivedAt: Long)

/**
 * The app's own copies of received texts (table inbound_sms), for deletion
 * (issue #1014). Delivery never writes provider_id into inbound_sms; the link
 * to Android's row is in the delivery journal, sms_delivery_v1, which gave the
 * copy its generation and received_at.
 */
internal class PrivateInboundCopies(private val sql: SqlDatabase) {

    /**
     * Removes the copies of the provider rows [smsIds], of the [texts] with
     * exactly that content (the journal has no link when the acknowledgment
     * was lost), and of the whole thread [threadKey] when given.
     * True only when a second look finds none left.
     *
     * [texts] is keyed by provider row id. Their open journal entries are
     * acknowledged with that id, so a redelivery of the same message is a
     * duplicate and does not store the deleted text again.
     */
    fun remove(threadKey: String?, smsIds: Set<Long>, texts: Map<Long, InboxText>, regions: Map<Int, String> = emptyMap()): Boolean {
        sql.transaction {
            texts.forEach { (row, text) ->
                sql.execute(
                    """
                    UPDATE sms_delivery_v1 SET provider_id = ?, alert_decided = 1
                    WHERE provider_id IS NULL AND EXISTS (
                        SELECT 1 FROM inbound_sms c
                        WHERE c.generation = sms_delivery_v1.generation AND c.received_at = sms_delivery_v1.received_at
                          AND c.subscription_id = ? AND c.sender = ? AND c.body = ? AND c.received_at = ?)
                    """.trimIndent(),
                    listOf(row, text.subscriptionId, text.sender, text.body, text.receivedAt),
                )
            }
            find(threadKey, smsIds, texts, regions).forEach { id ->
                sql.execute("DELETE FROM sms_alert WHERE message_id = ?", listOf(id))
                sql.execute("DELETE FROM inbound_sms WHERE id = ?", listOf(id))
            }
        }
        return find(threadKey, smsIds, texts, regions).isEmpty()
    }

    private fun find(threadKey: String?, smsIds: Set<Long>, texts: Map<Long, InboxText>, regions: Map<Int, String>): List<Long> =
        sql.query(
            """
            SELECT c.id, c.subscription_id, c.sender, c.body, c.received_at, c.provider_id,
                   j.provider_id AS journal_id
            FROM inbound_sms c LEFT JOIN sms_delivery_v1 j
              ON j.generation = c.generation AND j.received_at = c.received_at
            """.trimIndent(),
        ).filter { row ->
            val text = InboxText(
                (row.getValue("subscription_id") as Number).toInt(),
                row.getValue("sender") as String,
                row.getValue("body") as String,
                (row.getValue("received_at") as Number).toLong(),
            )
            (row["provider_id"] as? Number)?.toLong() in smsIds ||
                (row["journal_id"] as? Number)?.toLong() in smsIds ||
                texts.containsValue(text) ||
                threadKey != null && CarrierSmsHistoryMapper.carrierThreadKey(text.subscriptionId, text.sender, regions[text.subscriptionId]) == threadKey
        }.map { (it.getValue("id") as Number).toLong() }
}
