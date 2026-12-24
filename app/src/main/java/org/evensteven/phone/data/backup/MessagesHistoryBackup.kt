package org.evensteven.phone.data.backup

import org.evensteven.phone.eventlog.messages.ConversationSeqRow
import org.evensteven.phone.eventlog.messages.VoipMessageRow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Issue #987: the texts part of a backup file, passphrase-protected only.
 *
 * Rows keep every column of [VoipMessageRow] except the implicit rowid: restore inserts them
 * oldest insertion first, so SQLite reassigns rowids in the same relative order and the #609
 * insert-order tie-break (`ORDER BY rowid`) keeps its meaning. [ConversationSeqRow.seq] is
 * AUTOINCREMENT and is never reused, so it is not carried either: the rows are re-published in
 * seq order and assignment order alone defines the merged order.
 */
object MessagesHistoryBackup {

    fun encode(rows: List<VoipMessageRow>, seqs: List<ConversationSeqRow>): JSONObject = JSONObject()
        .put(
            "rows", JSONArray(rows.map(::rowObject))
        )
        .put(
            "seqs", JSONArray(seqs.sortedBy { it.seq }.map { seq -> JSONObject().put("source", seq.source).put("sourceId", seq.sourceId) })
        )

    private fun rowObject(row: VoipMessageRow): JSONObject = JSONObject()
        .put("id", row.id)
        .put("threadKey", row.threadKey)
        .put("accountId", row.accountId)
        .put("remoteAddress", row.remoteAddress)
        .put("remoteDisplayName", row.remoteDisplayName)
        .put("body", row.body)
        .put("direction", row.direction)
        .put("status", row.status)
        .put("transport", row.transport)
        .put("timestampMs", row.timestampMs)
        .put("isRead", row.isRead)
        .put("errorDetail", row.errorDetail)
        .put("sendAttemptStarted", row.sendAttemptStarted)
        .put("copyId", row.copyId)
        .also { announcedOf(row)?.let { value -> it.put("announced", value) } }

    /** Throws JSONException on a damaged part; the caller maps it to DAMAGED before any write. */
    fun rows(part: JSONObject): List<VoipMessageRow> {
        val rows = part.getJSONArray("rows")
        return (0 until rows.length()).map { n ->
            val o = rows.getJSONObject(n)
            VoipMessageRow(
                id = o.getString("id"),
                threadKey = o.getString("threadKey"),
                accountId = o.getString("accountId"),
                remoteAddress = o.getString("remoteAddress"),
                remoteDisplayName = o.getString("remoteDisplayName"),
                body = o.getString("body"),
                direction = o.getString("direction"),
                status = o.getString("status"),
                transport = o.getString("transport"),
                timestampMs = o.getLong("timestampMs"),
                isRead = o.getInt("isRead"),
                errorDetail = o.getString("errorDetail"),
                sendAttemptStarted = o.getInt("sendAttemptStarted"),
                copyId = if (o.isNull("copyId")) null else o.getString("copyId"),
            )
        }
    }

    /** Throws JSONException on a damaged part. */
    fun seqs(part: JSONObject): List<ConversationSeqRow> {
        val seqs = part.getJSONArray("seqs")
        return (0 until seqs.length()).map { n ->
            val o = seqs.getJSONObject(n)
            ConversationSeqRow(source = o.getString("source"), sourceId = o.getString("sourceId"))
        }
    }

    /** #950's `announced` column by id, when the exporter's schema had it; empty on this base. */
    fun backupAnnounced(part: JSONObject): Map<String, Int> {
        val rows = part.getJSONArray("rows")
        val out = HashMap<String, Int>()
        for (n in 0 until rows.length()) {
            val o = rows.getJSONObject(n)
            if (o.has("announced")) {
                val value = o.getInt("announced")
                // #950 writes only 0 (not yet announced) and 1 (spent); anything else is crafted.
                if (value !in 0..1) throw JSONException("announced out of range: $value")
                out[o.getString("id")] = value
            }
        }
        return out
    }

    private val announcedField by lazy {
        runCatching { VoipMessageRow::class.java.getDeclaredField("announced").apply { isAccessible = true } }.getOrNull()
    }

    private fun announcedOf(row: VoipMessageRow): Int? = announcedField?.get(row) as? Int
}
