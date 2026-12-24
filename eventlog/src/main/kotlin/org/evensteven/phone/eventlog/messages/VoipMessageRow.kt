package org.evensteven.phone.eventlog.messages

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One persisted VoIP text message (#18/#851), the encrypted replacement for the
 * legacy plaintext `voip_messages` table.
 *
 * Column names and types are kept identical to the legacy SQLiteOpenHelper
 * schema on purpose: the public facade (`VoipMessageStore` /
 * `VoipMessageRepository`) and its pure record mapper (`VoipMessageRecordMapper`)
 * stay unchanged, so only the storage underneath changes. `id` is a TEXT
 * primary key (engine/provider supplied or a UUID); the table keeps SQLite's
 * implicit `rowid`, which is the #609 insert-order tiebreak. A same-id
 * redelivery must UPDATE in place (Room `@Upsert`), never DELETE+INSERT, so the
 * rowid of an existing message never changes.
 *
 * `status` and `transport` are stored by enum name (see
 * `org.evensteven.phone.model.VoipMessageStatus` / `VoipMessageTransport`):
 * declaration order carries no storage meaning. `error_detail` is the engine's
 * verbatim failure text (bounded by the producer); a SIP status code inside it
 * follows RFC 3261 §7.2 (`Status-Line = SIP-Version SP Status-Code SP
 * Reason-Phrase CRLF`) and the §21 code registry, and is never invented.
 * Nothing here is audio or an attachment: media lives outside this table and
 * is referenced by the message id (see `ProviderMediaStore`).
 *
 * Encryption is whole-database SQLCipher ([VoipMessagesDatabase]): every value
 * in this table, including bodies and remote addresses, is encrypted at rest.
 */
@Entity(
    tableName = "voip_messages",
    indices = [Index(value = ["thread_key", "timestamp_ms"], name = "idx_voip_msg_thread_ts")],
)
data class VoipMessageRow(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,

    @ColumnInfo(name = "thread_key")
    val threadKey: String,

    @ColumnInfo(name = "account_id")
    val accountId: String,

    @ColumnInfo(name = "remote_address")
    val remoteAddress: String,

    @ColumnInfo(name = "remote_display_name")
    val remoteDisplayName: String,

    @ColumnInfo(name = "body")
    val body: String,

    @ColumnInfo(name = "direction")
    val direction: String,

    @ColumnInfo(name = "status")
    val status: String,

    @ColumnInfo(name = "transport")
    val transport: String,

    @ColumnInfo(name = "timestamp_ms")
    val timestampMs: Long,

    /** INTEGER 0/1 exactly as the legacy column; the mapper accepts both shapes. */
    @ColumnInfo(name = "is_read")
    val isRead: Int = 0,

    @ColumnInfo(name = "error_detail")
    val errorDetail: String = "",

    /** 1 while a provider send that cannot be repeated safely has begun and has no outcome (SendAttemptLog). */
    @ColumnInfo(name = "send_attempt_started", defaultValue = "0")
    val sendAttemptStarted: Int = 0,

    /**
     * Pairs the two copies of a short text (`SmsCopies`): null = nothing known, [COPY_EXPECTED] = a
     * mailbox text whose SIP copy may still come, else the id of the second copy, which has no row.
     */
    @ColumnInfo(name = "copy_id")
    val copyId: String? = null,

    /**
     * #950: 1 once this incoming text's notification was announced (or its
     * announce was deliberately skipped as a repeat). 0 from the insert on is
     * the durable announce intent: a crash between storing the text and
     * announcing it leaves 0, and the startup sweep announces it once.
     */
    @ColumnInfo(name = "announced", defaultValue = "0")
    val announced: Int = 0,
) {
    companion object {
        const val COPY_EXPECTED = ""
    }
}
