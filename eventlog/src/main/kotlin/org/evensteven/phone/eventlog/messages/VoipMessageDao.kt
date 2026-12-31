package org.evensteven.phone.eventlog.messages

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert

/** What is needed for the startup reconcile of interrupted SIP sends (#842 NETLOSS-5). */
data class IdStatus(
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "status") val status: String,
    @ColumnInfo(name = "timestamp_ms") val timestampMs: Long,
    @ColumnInfo(name = "error_detail") val errorDetail: String,
)

/** An address and the thread its texts are in, read by the account-domain thread migration. */
data class ThreadAddressRow(
    @ColumnInfo(name = "remote_address") val remoteAddress: String,
    @ColumnInfo(name = "thread_key") val threadKey: String,
)

/** The preview and unread count are independent of an earlier send that needs attention. */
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
    @ColumnInfo(name = "status") val status: String,
    @ColumnInfo(name = "direction") val direction: String,
    @ColumnInfo(name = "earlier_id") val earlierId: String?,
    @ColumnInfo(name = "earlier_status") val earlierStatus: String?,
    @ColumnInfo(name = "earlier_transport") val earlierTransport: String?,
    @ColumnInfo(name = "send_count") val sendCount: Int,
)

data class UnresolvedSendRow(val id: String, val status: String, val transport: String)

/**
 * Storage access for the encrypted VoIP message database. This is the
 * foundation-owned replacement of the legacy raw-SQL adapter; every query
 * below keeps the legacy SQL's semantics exactly:
 *
 * - `ORDER BY rowid DESC` is the #609 display order: insert order only, so a
 *   wall-clock jump never reorders a thread; `timestamp_ms` is display-only.
 * - The conversation list joins each thread to its `MAX(rowid)` row, so the
 *   preview/last-message identity is the latest INSERTED row, not the
 *   wall-newest one, and lists `ORDER BY m.rowid DESC`.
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

    /** Issue #987 backup: every stored text oldest insertion first. */
    @Query("SELECT * FROM voip_messages ORDER BY rowid ASC")
    fun allByRowid(): List<VoipMessageRow>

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

    /** The same over every line, also those whose source is gone. */
    @Query("SELECT * FROM voip_messages WHERE status = :status ORDER BY rowid DESC LIMIT :limit")
    fun byStatusOnEveryLine(status: String, limit: Int): List<VoipMessageRow>

    /** Returns the number of rows changed: 0 means the message is not stored. */
    @Query("UPDATE voip_messages SET send_attempt_started = :started WHERE id = :id")
    fun setSendAttemptStarted(id: String, started: Int): Int

    @Query("SELECT send_attempt_started FROM voip_messages WHERE id = :id")
    fun sendAttemptStarted(id: String): Int?

    /** SIP texts that came between the two times and have no second copy yet; newest first. */
    @Query(
        "SELECT * FROM voip_messages WHERE account_id = :accountId AND direction = 'INCOMING' " +
            "AND timestamp_ms BETWEEN :fromMs AND :toMs AND transport = 'SIP_SIMPLE' AND copy_id IS NULL " +
            "ORDER BY rowid DESC LIMIT 200"
    )
    fun unpairedSip(accountId: String, fromMs: Long, toMs: Long): List<VoipMessageRow>

    /** The same for mailbox texts whose SIP copy may still come (VoipMessageRow.COPY_EXPECTED). */
    @Query(
        "SELECT * FROM voip_messages WHERE account_id = :accountId AND direction = 'INCOMING' " +
            "AND timestamp_ms BETWEEN :fromMs AND :toMs AND transport = 'VOIP_SMS_GATEWAY' AND copy_id = '' " +
            "ORDER BY rowid DESC LIMIT 200"
    )
    fun unpairedMailbox(accountId: String, fromMs: Long, toMs: Long): List<VoipMessageRow>

    /** The stored text whose second copy has this id. An empty id is no copy. */
    @Query(
        "SELECT * FROM voip_messages WHERE account_id = :accountId AND copy_id = :copyId AND copy_id != '' " +
            "ORDER BY rowid DESC LIMIT 1"
    )
    fun pairedWith(accountId: String, copyId: String): VoipMessageRow?

    @Query("UPDATE voip_messages SET copy_id = :copyId WHERE id = :id")
    fun setCopyId(id: String, copyId: String)

    @Query("UPDATE voip_messages SET is_read = 1 WHERE thread_key = :threadKey AND is_read = 0")
    fun markThreadRead(threadKey: String)

    @Query("UPDATE voip_messages SET status = :status, error_detail = :errorDetail WHERE id = :id")
    fun updateStatus(id: String, status: String, errorDetail: String)

    @Query("UPDATE voip_messages SET status = 'SENDING', error_detail = :count WHERE id = :id AND status IN ('QUEUED', 'SENDING')")
    fun markPieceSending(id: String, count: String): Int

    @Query("DELETE FROM voip_messages WHERE id = :id")
    fun deleteById(id: String)

    @Query("DELETE FROM voip_messages WHERE thread_key = :threadKey")
    fun deleteThread(threadKey: String)

    @Query("SELECT COUNT(*) FROM voip_messages")
    fun count(): Long

    /** #950: incoming SIP texts stored but never announced (crash between store and announce), oldest first. */
    @Query(
        "SELECT * FROM voip_messages WHERE direction = 'INCOMING' AND transport = 'SIP_SIMPLE' " +
            "AND announced = 0 ORDER BY rowid ASC LIMIT :limit"
    )
    fun unannouncedIncomingSip(limit: Int): List<VoipMessageRow>

    /** #950: the announce intent is spent; the startup sweep and the live intake both mark it. */
    @Query("UPDATE voip_messages SET announced = 1 WHERE id = :id")
    fun markAnnounced(id: String): Int

    /** QUEUED/SENDING rows of one transport at process start (reconcile). */
    @Query("SELECT id, status, timestamp_ms, error_detail FROM voip_messages WHERE transport = :transport AND status IN (:statuses)")
    fun rowsWithStatus(transport: String, statuses: List<String>): List<IdStatus>

    /** Each address and thread once, not every text: this runs in Application.onCreate. */
    @Query("SELECT DISTINCT remote_address, thread_key FROM voip_messages NOT INDEXED WHERE account_id = :accountId")
    fun threadAddresses(accountId: String): List<ThreadAddressRow>

    @Query(
        "UPDATE voip_messages SET remote_address = :newAddress, thread_key = :newKey " +
            "WHERE account_id = :accountId AND remote_address = :oldAddress AND thread_key = :oldKey"
    )
    fun updateThreadIdentity(accountId: String, oldAddress: String, oldKey: String, newAddress: String, newKey: String)

    /**
     * Keep the last insert as preview even when an older send fails later (#1624).
     * Only explicit problems can outlive the preview. SIP server acceptance
     * (SENT) is not one. Counting unread texts through the thread index
     * reads, and decrypts, a page per text, and a long history then blocks the store for long.
     */
    @Query(
        """
        SELECT m.thread_key, m.account_id, m.remote_address, m.remote_display_name,
               m.body, m.timestamp_ms, m.transport,
               latest.unread_cnt AS unread_cnt,
               m.id, m.status, m.direction,
               earlier.id AS earlier_id, earlier.status AS earlier_status,
               earlier.transport AS earlier_transport, latest.send_count AS send_count
        FROM voip_messages m
        INNER JOIN (
            SELECT thread_key, MAX(rowid) AS max_rowid, SUM(is_read = 0) AS unread_cnt,
                   MAX(CASE WHEN direction = 'OUTGOING' AND status IN ('FAILED', 'REJECTED', 'UNKNOWN')
                            THEN rowid END) AS send_rowid,
                   SUM(direction = 'OUTGOING' AND status IN ('FAILED', 'REJECTED', 'UNKNOWN')) AS send_count
            FROM voip_messages NOT INDEXED
            GROUP BY thread_key
        ) latest ON m.rowid = latest.max_rowid
        LEFT JOIN voip_messages earlier ON earlier.rowid = latest.send_rowid
            AND latest.send_rowid <> latest.max_rowid
        ORDER BY m.rowid DESC
        """
    )
    fun conversations(): List<ConversationProjection>

    /** Only needed if the newest failure was seen and another could still be unseen. */
    @Query(
        """
        SELECT id, status, transport FROM voip_messages
        WHERE thread_key = :threadKey AND direction = 'OUTGOING'
          AND status IN ('FAILED', 'REJECTED', 'UNKNOWN')
        ORDER BY rowid DESC
        """
    )
    fun unresolvedSends(threadKey: String): List<UnresolvedSendRow>

    @Query("SELECT source, source_id, seq FROM merged_conv_seq")
    fun conversationSeqs(): List<ConversationSeqRow>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertConversationSeq(row: ConversationSeqRow): Long

    @Query("DELETE FROM merged_conv_seq WHERE source = :source AND source_id = :sourceId")
    fun deleteConversationSeq(source: String, sourceId: String)
}
