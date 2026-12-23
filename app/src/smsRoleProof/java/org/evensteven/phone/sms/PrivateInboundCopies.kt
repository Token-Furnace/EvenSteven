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
     */
    fun remove(threadKey: String?, smsIds: Set<Long>, texts: Set<InboxText>): Boolean {
        sql.transaction {
            find(threadKey, smsIds, texts).forEach { id ->
                sql.execute("DELETE FROM sms_alert WHERE message_id = ?", listOf(id))
                sql.execute("DELETE FROM inbound_sms WHERE id = ?", listOf(id))
            }
        }
        return find(threadKey, smsIds, texts).isEmpty()
    }

    private fun find(threadKey: String?, smsIds: Set<Long>, texts: Set<InboxText>): List<Long> =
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
                text in texts ||
                threadKey != null && CarrierSmsHistoryMapper.carrierThreadKey(text.subscriptionId, text.sender) == threadKey
        }.map { (it.getValue("id") as Number).toLong() }
}
