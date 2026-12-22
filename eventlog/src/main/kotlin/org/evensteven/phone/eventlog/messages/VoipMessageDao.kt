package org.evensteven.phone.eventlog.messages

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert

/** id/status pair for the startup reconcile of interrupted SIP sends (#842 NETLOSS-5). */
data class IdStatus(
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "status") val status: String,
)

/** Storage identity of one message row, read by the account-domain thread migration. */
data class ThreadAddressRow(
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "remote_address") val remoteAddress: String,
    @ColumnInfo(name = "thread_key") val threadKey: String,
)

/** One conversation-list row; the SQL is the legacy preview query, unchanged. */
data class ConversationProjection(
    @ColumnInfo(name = "thread_key") val threadKey: String,
    @ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "remote_address") val remoteAddress: String,
    @ColumnInfo(name = "remote_display_name") val remoteDisplayName: String,
    @ColumnInfo(name = "body") val body: String,
    @ColumnInfo(name = "timestamp_ms") val timestampMs: Long,
    @ColumnInfo(name = "transport") val transport: String,
    @ColumnInfo(name = "unread_cnt") val unreadCount: Int,
    @ColumnInfo(name = "id") val id: String,
)

/**
 * Storage access for the encrypted VoIP message database. This is the
 * foundation-owned replacement of the legacy raw-SQL adapter; every query
 * below keeps the legacy SQL's semantics exactly:
 *
 * - `ORDER BY rowid DESC` is the #609 display order: rowid is the PRIMARY
 *   display key (insertion order, persisted at insert and stable per id; a
 *   same-id redelivery updates the row in place, see [upsert]). timestamp_ms
 *   is wall-clock and display-only: a backward wall-clock jump must never
 *   reorder a thread.
 * - The conversation list joins each thread to its `MAX(rowid)` row, so the
 *   preview/last-message identity is the latest INSERTED row, not the
 *   wall-newest one, and lists `ORDER BY m.rowid DESC` (GROUP BY thread_key).
 * - `is_read` stays the legacy INTEGER 0/1.
 */
@Dao
interface VoipMessageDao {

    /**
     * Insert or update by primary key. Room's upsert adapter inserts and, on a
     * primary-key conflict, runs an UPDATE by key - it never uses
     * INSERT OR REPLACE, so an existing row keeps its rowid (a redelivered
     * message must not jump to the newest tie position). Verified in the
     * generated DAO implementation.
     */
    @Upsert
    fun upsert(row: VoipMessageRow)

    @Query("SELECT * FROM voip_messages WHERE id = :id LIMIT 1")
    fun byId(id: String): VoipMessageRow?

    /** Newest first; the caller reverses for the oldest-first thread view. */
    @Query(
        "SELECT * FROM voip_messages WHERE thread_key = :threadKey " +
            "ORDER BY rowid DESC LIMIT :limit"
    )
    fun forThread(threadKey: String, limit: Int): List<VoipMessageRow>

    /** Newest first, bounded; the caller reverses (provider send reconciliation). */
    @Query(
        "SELECT * FROM voip_messages WHERE account_id = :accountId AND status = :status " +
            "ORDER BY rowid DESC LIMIT :limit"
    )
    fun byStatus(accountId: String, status: String, limit: Int): List<VoipMessageRow>

    @Query("UPDATE voip_messages SET is_read = 1 WHERE thread_key = :threadKey AND is_read = 0")
    fun markThreadRead(threadKey: String)

    @Query("UPDATE voip_messages SET status = :status, error_detail = :errorDetail WHERE id = :id")
    fun updateStatus(id: String, status: String, errorDetail: String)

    @Query("DELETE FROM voip_messages WHERE id = :id")
    fun deleteById(id: String)

    @Query("DELETE FROM voip_messages WHERE thread_key = :threadKey")
    fun deleteThread(threadKey: String)

    @Query("SELECT COUNT(*) FROM voip_messages")
    fun count(): Long

    /** QUEUED/SENDING rows of one transport at process start (reconcile). */
    @Query("SELECT id, status FROM voip_messages WHERE transport = :transport AND status IN (:statuses)")
    fun rowsWithStatus(transport: String, statuses: List<String>): List<IdStatus>

    @Query("SELECT id, remote_address, thread_key FROM voip_messages WHERE account_id = :accountId")
    fun threadAddresses(accountId: String): List<ThreadAddressRow>

    @Query("UPDATE voip_messages SET remote_address = :remoteAddress, thread_key = :threadKey WHERE id = :id")
    fun updateThreadIdentity(id: String, remoteAddress: String, threadKey: String)

    /** Conversation snapshot; the same SQL as the #609 legacy refresh query. */
    @Query(
        """
        SELECT m.thread_key, m.account_id, m.remote_address, m.remote_display_name,
               m.body, m.timestamp_ms, m.transport,
               (SELECT COUNT(*) FROM voip_messages u WHERE u.thread_key = m.thread_key AND u.is_read = 0) AS unread_cnt,
               m.id
        FROM voip_messages m
        INNER JOIN (
            SELECT thread_key, MAX(rowid) AS max_rowid
            FROM voip_messages
            GROUP BY thread_key
        ) latest ON m.thread_key = latest.thread_key AND m.rowid = latest.max_rowid
        GROUP BY m.thread_key
        ORDER BY m.rowid DESC
        """
    )
    fun conversations(): List<ConversationProjection>

    @Query("SELECT source, source_id, seq FROM merged_conv_seq")
    fun conversationSeqs(): List<ConversationSeqRow>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertConversationSeq(row: ConversationSeqRow): Long

    @Query("DELETE FROM merged_conv_seq WHERE source = :source AND source_id = :sourceId")
    fun deleteConversationSeq(source: String, sourceId: String)
}
