package org.evensteven.phone.messaging

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.data.MergedSeqKey
import org.evensteven.phone.data.MergedSeqOrdering
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import java.util.UUID

/**
 * :app adapter for [VoipMessageStore] (#18): SQLite persistence plus the
 * StateFlow surface the UI already consumes. Conversation policy (thread
 * keys, record construction, row mapping) lives transport-free in
 * :core-messaging; this class only stores rows and publishes snapshots.
 * Local-only, 100% offline, zero GMS, zero cloud sync.
 */
class VoipMessageRepository(context: Context) : VoipMessageStore {

    private val dbHelper = MessageDbHelper(context.applicationContext)
    private val providerPrefs = context.applicationContext.getSharedPreferences("provider_messages", Context.MODE_PRIVATE)

    private val _conversations = MutableStateFlow<List<VoipConversation>>(emptyList())
    val conversations: StateFlow<List<VoipConversation>> = _conversations.asStateFlow()

    private val _totalUnreadCount = MutableStateFlow(0)
    val totalUnreadCount: StateFlow<Int> = _totalUnreadCount.asStateFlow()

    /** Monotonic revision counter incremented on any DB change so open chat threads refresh immediately. */
    private val _messagesVersion = MutableStateFlow(0L)
    val messagesVersion: StateFlow<Long> = _messagesVersion.asStateFlow()

    /**
     * NETLOSS-5: engine callbacks and the row insert race (the engine can
     * emit a terminal state before the coordinator has persisted the row).
     * A status for an unknown id is held here and applied when the row
     * arrives; [statusLock] makes "query then hold" atomic with
     * "insert then consume".
     */
    private val statusLock = Any()
    private val pendingStatusUpdates = HashMap<String, Pair<VoipMessageStatus, String>>()

    /** Reentrant: "is it the second copy" and the insert are one step, SIP and mailbox run on different threads. */
    private val copyLock = Any()

    init {
        ensureSendAttemptColumn()
        ensureCopyColumn()
        reconcileInterruptedSipSends()
        refreshConversations()
    }

    override fun recordIncoming(
        accountId: String,
        remoteAddress: String,
        remoteDisplayName: String,
        body: String,
        transport: VoipMessageTransport,
        externalId: String,
        timestampMs: Long?,
        isRead: Boolean
    ): VoipMessage {
        val msg = VoipMessageFactory.incoming(
            accountId = accountId,
            remoteAddress = remoteAddress,
            remoteDisplayName = remoteDisplayName,
            body = body,
            transport = transport,
            externalId = externalId,
            timestampMs = timestampMs ?: System.currentTimeMillis(),
            isRead = isRead,
            newId = { UUID.randomUUID().toString() }
        )
        insertOrReplace(msg)
        refreshConversations()
        return msg
    }

    fun <T> oneCopyAtATime(block: () -> T): T = synchronized(copyLock, block)

    /** A text that came by SIP; null when it is stored already because the line's mailbox was faster. */
    fun recordSipIncoming(
        accountId: String,
        remoteAddress: String,
        remoteDisplayName: String,
        body: String,
        messageId: String,
    ): VoipMessage? = oneCopyAtATime {
        val id = messageId.ifBlank { UUID.randomUUID().toString() }
        val now = System.currentTimeMillis()
        // A message with this id is the same SIP MESSAGE again and updates its row.
        if (getMessage(id) == null && isSecondCopy(accountId, SmsCopies.Way.SIP, id, remoteAddress, body, now)) {
            Log.i(TAG, "sip text is already stored from the mailbox")
            null
        } else {
            recordIncoming(accountId, remoteAddress, remoteDisplayName, body, VoipMessageTransport.SIP_SIMPLE, id, now, false)
        }
    }

    /** See [SmsCopies]; call inside [oneCopyAtATime] together with the insert. */
    fun isSecondCopy(accountId: String, way: SmsCopies.Way, id: String, peer: String, text: String, timeMs: Long): Boolean =
        SmsCopies(copyRows).isSecondCopy(accountId, way, id, peer, text, timeMs)

    /** This mailbox text is a short one: its SIP copy may still come. */
    fun expectSipCopy(messageId: String) = setCopyId(messageId, COPY_EXPECTED)

    /** True when this message is stored, also when only its other copy is. */
    fun isStored(accountId: String, messageId: String): Boolean =
        getMessage(messageId) != null || copyRows.pairedWith(accountId, messageId) != null

    private val copyRows = object : SmsCopies.Rows {
        override fun unpaired(accountId: String, way: SmsCopies.Way, fromMs: Long, toMs: Long) = queryMessages(
            if (way == SmsCopies.Way.SIP) UNPAIRED_SIP else UNPAIRED_MAILBOX,
            arrayOf(accountId, fromMs.toString(), toMs.toString()),
            200,
        ).asReversed().map(::copyRow)

        override fun pairedWith(accountId: String, copyId: String) =
            if (copyId.isEmpty()) null else queryMessages(PAIRED_WITH, arrayOf(accountId, copyId), 1).firstOrNull()?.let(::copyRow)

        override fun pair(rowId: String, copyId: String) = setCopyId(rowId, copyId)

        private fun copyRow(message: VoipMessage) =
            SmsCopies.Row(message.id, message.remoteAddress, message.body, message.timestampMs)
    }

    private fun setCopyId(messageId: String, copyId: String) {
        dbHelper.writableDatabase.update(
            TABLE_MESSAGES, ContentValues().apply { put("copy_id", copyId) }, "id = ?", arrayOf(messageId),
        )
    }

    override fun recordOutgoing(
        accountId: String,
        remoteAddress: String,
        remoteDisplayName: String,
        body: String,
        status: VoipMessageStatus,
        transport: VoipMessageTransport,
        externalId: String,
        errorDetail: String,
        timestampMs: Long?
    ): VoipMessage {
        val msg = VoipMessageFactory.outgoing(
            accountId = accountId,
            remoteAddress = remoteAddress,
            remoteDisplayName = remoteDisplayName,
            body = body,
            status = status,
            transport = transport,
            externalId = externalId,
            errorDetail = errorDetail,
            timestampMs = timestampMs ?: System.currentTimeMillis(),
            newId = { UUID.randomUUID().toString() }
        )
        insertOrReplace(msg)
        refreshConversations()
        return msg
    }

    override fun updateStatus(messageId: String, status: VoipMessageStatus, errorDetail: String) {
        // read -> decide -> write stays inside one lock: two concurrent
        // terminal callbacks for the same id must not both act on the same
        // pre-write row and let the last write win (first terminal wins).
        val changed = synchronized(statusLock) {
            val row = getMessage(messageId)
            if (row == null) {
                // A late FAILED (or any status) callback for an untracked id
                // must not vanish silently: hold it for the row insert and
                // record the category. Category/status only - no content.
                // Only terminal values are held (a non-terminal one would just
                // rewrite the SENDING row the insert creates anyway), the
                // first held terminal wins, and the hold is bounded: at the
                // cap newer holds are dropped, never silently.
                if (status == VoipMessageStatus.SENDING ||
                    status == VoipMessageStatus.QUEUED ||
                    status == VoipMessageStatus.RECEIVED
                ) {
                    Log.w(TAG, "message status ignored category=unknown_message status=$status")
                } else if (pendingStatusUpdates.size >= MAX_PENDING_STATUS_UPDATES) {
                    Log.w(TAG, "message status dropped category=unknown_message status=$status")
                } else {
                    pendingStatusUpdates.putIfAbsent(messageId, status to errorDetail)
                    Log.w(TAG, "message status held category=unknown_message status=$status")
                }
                false
            } else {
                val next = nextStatusUpdate(row, status, errorDetail)
                if (next == null) {
                    Log.w(TAG, "message status update ignored current=${row.status} incoming=$status")
                    false
                } else {
                    writeStatusLocked(messageId, next.first, next.second)
                    true
                }
            }
        }
        if (changed) refreshConversations()
    }

    /**
     * The honest next status for [row], or null when the event changes
     * nothing. SIP MESSAGE rows follow [SipMessageOutcomePolicy]: a 2xx is
     * only SENT (server acceptance), a final error is FAILED, no verdict is
     * UNKNOWN, and a settled outcome is never overwritten. Other transports
     * keep their own reconciliation (ProviderMessageSync / carrier reports).
     */
    private fun nextStatusUpdate(
        row: VoipMessage,
        status: VoipMessageStatus,
        errorDetail: String
    ): Pair<VoipMessageStatus, String>? {
        if (row.transport != VoipMessageTransport.SIP_SIMPLE) return status to errorDetail
        val outcome = when (status) {
            VoipMessageStatus.SENT, VoipMessageStatus.DELIVERED ->
                SipMessageOutcomePolicy.Outcome.Accepted
            VoipMessageStatus.FAILED ->
                SipMessageOutcomePolicy.Outcome.Failed(errorDetail)
            VoipMessageStatus.UNKNOWN ->
                SipMessageOutcomePolicy.Outcome.NotConfirmed
            else -> return null
        }
        val update = SipMessageOutcomePolicy.decide(row.status, outcome) ?: return null
        return update.status to update.errorDetail
    }

    /** Row write; the caller holds [statusLock]. */
    private fun writeStatusLocked(messageId: String, status: VoipMessageStatus, errorDetail: String) {
        val values = ContentValues().apply {
            put("status", status.name)
            put("error_detail", errorDetail)
        }
        dbHelper.writableDatabase.update(
            TABLE_MESSAGES,
            values,
            "id = ?",
            arrayOf(messageId)
        )
    }

    /**
     * NETLOSS-5: a QUEUED/SENDING SIP MESSAGE row at process start can never
     * receive its engine callback - the engine and its listeners died with
     * the previous process. The outcome is unknown (the message may already
     * have reached the server), so it becomes UNKNOWN ("Not confirmed"):
     * never SENT, never FAILED (never offered for resend). Provider
     * transports own their own reconciliation and are untouched.
     */
    private fun reconcileInterruptedSipSends() {
        val db = dbHelper.writableDatabase
        val interrupted = mutableListOf<Pair<String, VoipMessageStatus>>()
        db.rawQuery(
            "SELECT id, status FROM $TABLE_MESSAGES WHERE transport = ? AND status IN (?, ?)",
            arrayOf(
                VoipMessageTransport.SIP_SIMPLE.name,
                VoipMessageStatus.QUEUED.name,
                VoipMessageStatus.SENDING.name
            )
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val status = runCatching { VoipMessageStatus.valueOf(cursor.getString(1)) }
                    .getOrNull()
                if (status != null) interrupted += cursor.getString(0) to status
            }
        }
        for ((id, status) in interrupted) {
            val update = SipMessageOutcomePolicy.decide(
                status,
                SipMessageOutcomePolicy.Outcome.NotConfirmed
            ) ?: continue
            val values = ContentValues().apply {
                put("status", update.status.name)
                put("error_detail", update.errorDetail)
            }
            db.update(TABLE_MESSAGES, values, "id = ?", arrayOf(id))
        }
        if (interrupted.isNotEmpty()) {
            Log.w(TAG, "reconciled interrupted SIP sends count=${interrupted.size} to ${VoipMessageStatus.UNKNOWN.name}")
        }
    }

    /**
     * Durable "attempt started" mark for a provider send (see SendAttemptLog).
     * Stored values: 0 = no mark, 1 = attempt on a route that must not repeat
     * after no answer, 2 = attempt on a retry-safe route (same reference may
     * repeat there). Marks written before the kind was recorded stay 1 and
     * fail closed.
     */
    fun markSendAttemptStarted(clientRef: String, retriesNoAnswer: Boolean = false) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("send_attempt_started", if (retriesNoAnswer) 2 else 1)
            }
            db.update(TABLE_MESSAGES, values, "id = ?", arrayOf(clientRef))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun isSendAttemptStarted(clientRef: String): Boolean = sendAttemptStartedValue(clientRef) != 0

    /** True when the marked attempt was made on a retry-safe route (value 2). */
    fun sendAttemptStartedOnRetrySafeRoute(clientRef: String): Boolean =
        sendAttemptStartedValue(clientRef) == 2

    private fun sendAttemptStartedValue(clientRef: String): Int {
        dbHelper.readableDatabase.query(
            TABLE_MESSAGES,
            arrayOf("send_attempt_started"),
            "id = ?",
            arrayOf(clientRef),
            null,
            null,
            null
        ).use { c ->
            if (!c.moveToFirst()) return 0
            return c.getInt(0)
        }
    }

    fun clearSendAttemptStarted(clientRef: String) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply { put("send_attempt_started", 0) }
            db.update(TABLE_MESSAGES, values, "id = ?", arrayOf(clientRef))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun ensureSendAttemptColumn() {
        val db = dbHelper.writableDatabase
        val columns = mutableListOf<String>()
        db.rawQuery("PRAGMA table_info($TABLE_MESSAGES)", null).use { c ->
            val idx = c.getColumnIndex("name")
            while (c.moveToNext()) columns += c.getString(idx)
        }
        if ("send_attempt_started" !in columns) {
            db.execSQL("ALTER TABLE $TABLE_MESSAGES ADD COLUMN send_attempt_started INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** Added on demand like the column above: DB_VERSION is pinned (see companion). */
    private fun ensureCopyColumn() {
        val db = dbHelper.writableDatabase
        val known = db.rawQuery("PRAGMA table_info($TABLE_MESSAGES)", null).use { c ->
            val idx = c.getColumnIndex("name")
            generateSequence { if (c.moveToNext()) c.getString(idx) else null }.any { it == "copy_id" }
        }
        if (!known) db.execSQL(ADD_COPY_COLUMN)
    }

    override fun markThreadRead(threadKey: String) {
        val values = ContentValues().apply { put("is_read", 1) }
        dbHelper.writableDatabase.update(
            TABLE_MESSAGES,
            values,
            "thread_key = ? AND is_read = 0",
            arrayOf(threadKey)
        )
        refreshConversations()
    }

    override fun getMessagesForThread(threadKey: String, limit: Int): List<VoipMessage> =
        queryMessages("thread_key = ?", arrayOf(threadKey), limit).asReversed()

    override fun conversationList(): List<VoipConversation> = _conversations.value

    override fun unreadTotal(): Int = _totalUnreadCount.value

    fun getMessage(messageId: String): VoipMessage? = queryMessages("id = ?", arrayOf(messageId), 1).firstOrNull()

    /** Oldest first. */
    fun getMessagesByStatus(accountId: String, status: VoipMessageStatus): List<VoipMessage> =
        queryMessages("account_id = ? AND status = ?", arrayOf(accountId, status.name), 200).asReversed()

    /** The same over every line, also those whose source is gone. */
    fun getMessagesByStatus(status: VoipMessageStatus): List<VoipMessage> =
        queryMessages("status = ?", arrayOf(status.name), 200).asReversed()

    /** Addresses already used on this line, latest first. */
    fun remoteAddresses(accountId: String): List<String> =
        _conversations.value.filter { it.accountId == accountId }.map { it.remoteAddress }

    /** How far this line has read its provider's message service ("" = never), per [ProviderMessagePort.cursorScope]. */
    fun providerCursor(accountId: String, scope: String): String =
        providerPrefs.getString(cursorKey(accountId, scope), "").orEmpty()

    fun saveProviderCursor(accountId: String, scope: String, cursor: String) {
        providerPrefs.edit().putString(cursorKey(accountId, scope), cursor).apply()
    }

    /** Where this line is in its mailbox; the cursor is the one of [NtfyMailboxPort.CURSOR_SCOPE]. */
    fun mailboxPlace(accountId: String) = MailboxPlace(
        key = providerPrefs.getString("mailbox-key:$accountId", "").orEmpty(),
        cursor = providerCursor(accountId, NtfyMailboxPort.CURSOR_SCOPE),
        passedOverFor = providerPrefs.getString("mailbox-passed-over:$accountId", null),
        resumeAt = providerPrefs.getString("mailbox-resume:$accountId", "").orEmpty(),
    )

    /** One edit: a new key with an old cursor would skip texts. */
    fun saveMailboxPlace(accountId: String, place: MailboxPlace) = providerPrefs.edit()
        .putString("mailbox-key:$accountId", place.key)
        .putString(cursorKey(accountId, NtfyMailboxPort.CURSOR_SCOPE), place.cursor)
        .putString("mailbox-passed-over:$accountId", place.passedOverFor)
        .putString("mailbox-resume:$accountId", place.resumeAt)
        .apply()

    fun providerHistoryDone(accountId: String): Boolean = providerPrefs.getBoolean("history:$accountId", false)

    fun markProviderHistoryDone(accountId: String) = providerPrefs.edit().putBoolean("history:$accountId", true).apply()

    /** Newest first. */
    private fun queryMessages(where: String, args: Array<String>, limit: Int): List<VoipMessage> {
        val out = mutableListOf<VoipMessage>()
        val db = dbHelper.readableDatabase
        db.query(
            TABLE_MESSAGES,
            null,
            where,
            args,
            null,
            null,
            // #609: rowid is the PRIMARY display key (insertion order, persisted
            // at insert and stable per id; a same-id redelivery updates the row
            // in place, see insertOrReplace). timestamp_ms is wall-clock and
            // display-only: a backward wall-clock jump must never reorder a
            // thread, so ordering is by rowid DESC, never timestamp_ms DESC.
            "rowid DESC",
            limit.toString()
        ).use { c ->
            val names = c.columnNames
            while (c.moveToNext()) {
                val row = HashMap<String, Any?>(names.size)
                for (name in names) {
                    val idx = c.getColumnIndexOrThrow(name)
                    row[name] = when (name) {
                        VoipMessageRecordMapper.COL_TIMESTAMP_MS -> c.getLong(idx)
                        VoipMessageRecordMapper.COL_IS_READ -> c.getInt(idx)
                        else -> if (c.isNull(idx)) null else c.getString(idx)
                    }
                }
                VoipMessageRecordMapper.fromRecord(row)?.let { out.add(it) }
            }
        }
        return out
    }

    override fun deleteMessage(messageId: String) {
        dbHelper.writableDatabase.delete(TABLE_MESSAGES, "id = ?", arrayOf(messageId))
        refreshConversations()
    }

    override fun deleteThread(threadKey: String) {
        dbHelper.writableDatabase.delete(TABLE_MESSAGES, "thread_key = ?", arrayOf(threadKey))
        refreshConversations()
    }

    /**
     * Merges any legacy split threads (e.g. bare "100" vs "100@pbx.local") into one canonical
     * thread per (accountId, user@domain) so sent and received messages always stay together.
     */
    override fun migrateThreadsForAccountDomain(accountId: String, accountDomain: String) {
        val cleanDomain = VoipMessageThreading.domainWithoutPort(accountDomain.trim().lowercase())
        if (accountId.isBlank() || cleanDomain.isEmpty()) return
        val db = dbHelper.writableDatabase
        val updates = mutableListOf<Triple<String, String, String>>()
        db.query(
            TABLE_MESSAGES,
            arrayOf("id", "remote_address", "thread_key"),
            "account_id = ?",
            arrayOf(accountId),
            null,
            null,
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val addr = c.getString(1)
                val oldKey = c.getString(2)
                val canonical = canonicalizeRemoteAddress(addr, cleanDomain)
                val newKey = threadKeyOf(accountId, canonical, cleanDomain)
                if (newKey != oldKey || canonical != addr) {
                    updates.add(Triple(id, canonical, newKey))
                }
            }
        }
        if (updates.isEmpty()) return
        db.beginTransaction()
        try {
            for ((id, canonical, newKey) in updates) {
                val values = ContentValues().apply {
                    put("remote_address", canonical)
                    put("thread_key", newKey)
                }
                db.update(TABLE_MESSAGES, values, "id = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        refreshConversations()
    }

    fun refreshConversations() {
        val db = dbHelper.readableDatabase
        val list = mutableListOf<VoipConversation>()
        var unreadTotal = 0

        // #609: preview/last row = latest INSERTED row (MAX(rowid)), not
        // wall-newest; list is rowid DESC, timestamp_ms display-only.
        val sql = """
            SELECT m.thread_key, m.account_id, m.remote_address, m.remote_display_name,
                   m.body, m.timestamp_ms, m.transport,
                   (SELECT COUNT(*) FROM $TABLE_MESSAGES u WHERE u.thread_key = m.thread_key AND u.is_read = 0) AS unread_cnt,
                   m.id
            FROM $TABLE_MESSAGES m
            INNER JOIN (
                SELECT thread_key, MAX(rowid) AS max_rowid
                FROM $TABLE_MESSAGES
                GROUP BY thread_key
            ) latest ON m.thread_key = latest.thread_key AND m.rowid = latest.max_rowid
            -- #609: preview row = latest INSERTED per thread (highest rowid),
            -- wall timestamp is display-only; a backward wall-clock jump must
            -- not make an older-stamped row win the preview. Conversation
            -- ordering is newest inserted first by preview row's rowid.
            GROUP BY m.thread_key
            ORDER BY m.rowid DESC
        """.trimIndent()

        db.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                val unread = c.getInt(7)
                unreadTotal += unread
                list.add(
                    VoipConversation(
                        threadKey = c.getString(0),
                        accountId = c.getString(1),
                        remoteAddress = c.getString(2),
                        remoteDisplayName = c.getString(3),
                        lastMessagePreview = c.getString(4),
                        lastTimestampMs = c.getLong(5),
                        unreadCount = unread,
                        transport = runCatching {
                            VoipMessageTransport.valueOf(c.getString(6))
                        }.getOrDefault(VoipMessageTransport.SIP_SIMPLE),
                        lastMessageId = c.getString(8)
                    )
                )
            }
        }
        _conversations.value = list
        _totalUnreadCount.value = unreadTotal
        _messagesVersion.value = _messagesVersion.value + 1L
    }

    /**
     * #609 merged-seq adapter (VoIP messages DB, parallel to the call-log
     * DB's `merged_call_seq`): one AUTOINCREMENT seq per conversation
     * last-message identity in `merged_conv_seq`, assigned in encounter
     * order (VoIP, carrier, blocked folder) per [MergedSeqOrdering]; a
     * changed last message is a new key and bubbles up. Off-main only.
     */
    fun assignMergedConversationSeqs(
        encounterOrder: List<MergedSeqKey>,
    ): Map<MergedSeqKey, Long> {
        val db = dbHelper.writableDatabase
        // Lazy-create guard: DB_VERSION is pinned (see companion), so
        // pre-existing installs never run an upgrade that could add
        // merged_conv_seq. CREATE TABLE IF NOT EXISTS at this write-path
        // entry (before any seq read below) creates it on first use and
        // is a no-op when it already exists, so repeating it is safe.
        db.execSQL(CONVERSATION_SEQ_SCHEMA)
        val existing = readMergedConversationSeqs()
        val newKeys = MergedSeqOrdering.newKeysInAssignOrder(existing.keys, encounterOrder)
        if (newKeys.isNotEmpty()) {
            db.beginTransaction()
            try {
                for (key in newKeys) {
                    val values = ContentValues().apply {
                        put("source", key.source)
                        put("source_id", key.sourceId)
                    }
                    db.insertWithOnConflict(
                        TABLE_CONVERSATION_SEQ, null, values,
                        SQLiteDatabase.CONFLICT_IGNORE,
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        var seqs = readMergedConversationSeqs()
        if (MergedSeqOrdering.shouldPrune(seqs.size)) {
            val visible = encounterOrder.toSet()
            val stale = seqs.keys - visible
            if (stale.isNotEmpty()) {
                db.beginTransaction()
                try {
                    for (key in stale) {
                        db.delete(
                            TABLE_CONVERSATION_SEQ,
                            "source = ? AND source_id = ?",
                            arrayOf(key.source, key.sourceId),
                        )
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                seqs = seqs.filterKeys { it in visible }
            }
        }
        return seqs
    }

    private fun readMergedConversationSeqs(): Map<MergedSeqKey, Long> {
        val seqs = LinkedHashMap<MergedSeqKey, Long>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT source, source_id, seq FROM $TABLE_CONVERSATION_SEQ",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                seqs[MergedSeqKey(cursor.getString(0), cursor.getString(1))] =
                    cursor.getLong(2)
            }
        }
        return seqs
    }

    private fun insertOrReplace(msg: VoipMessage) {
        val values = toContentValues(VoipMessageRecordMapper.toRecord(msg))
        // NETLOSS-5: consume a status held before the row existed, in the
        // same lock that updateStatus uses for "query then hold", so a
        // terminal engine event can never be stranded between the two.
        val held = synchronized(statusLock) {
            val db = dbHelper.writableDatabase
            // #609: the insert-order tiebreak sorts by rowid, so a same-id
            // redelivery must keep the row's original rowid. REPLACE deletes and
            // re-inserts (fresh rowid, message jumps to the newest tie), so update
            // the existing row in place first and insert only when absent.
            if (db.update(TABLE_MESSAGES, values, "id = ?", arrayOf(msg.id)) == 0) {
                db.insertWithOnConflict(
                    TABLE_MESSAGES,
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            pendingStatusUpdates.remove(msg.id)
        }
        if (held != null) updateStatus(msg.id, held.first, held.second)
    }

    private fun toContentValues(record: Map<String, Any?>): ContentValues {
        val values = ContentValues()
        for ((key, value) in record) {
            when (value) {
                null -> values.putNull(key)
                is String -> values.put(key, value)
                is Int -> values.put(key, value)
                is Long -> values.put(key, value)
                is Boolean -> values.put(key, if (value) 1 else 0)
                is Float -> values.put(key, value)
                is Double -> values.put(key, value)
                is Short -> values.put(key, value)
                is Byte -> values.put(key, value)
                else -> values.put(key, value.toString())
            }
        }
        return values
    }

    private class MessageDbHelper(context: Context) :
        SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE $TABLE_MESSAGES (
                    id TEXT PRIMARY KEY,
                    thread_key TEXT NOT NULL,
                    account_id TEXT NOT NULL,
                    remote_address TEXT NOT NULL,
                    remote_display_name TEXT NOT NULL,
                    body TEXT NOT NULL,
                    direction TEXT NOT NULL,
                    status TEXT NOT NULL,
                    transport TEXT NOT NULL,
                    timestamp_ms INTEGER NOT NULL,
                    is_read INTEGER NOT NULL DEFAULT 0,
                    error_detail TEXT NOT NULL DEFAULT '',
                    send_attempt_started INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX idx_voip_msg_thread_ts ON $TABLE_MESSAGES(thread_key, timestamp_ms)")
            // Fresh installs: create the additive seq table up front.
            // Existing installs get it lazily on the write path instead
            // of via a version bump (see assignMergedConversationSeqs).
            db.execSQL(CONVERSATION_SEQ_SCHEMA)
            // #609: rowid-primary ordering (queryMessages / refreshConversations)
            // is served by this index: SQLite ends every index with the rowid by itself
            // and refuses it as a named column ("no such column: rowid"), which crashed
            // fresh installs. The wall ts index stays for wall-filtered queries. IF NOT
            // EXISTS, no schema change, so DB_VERSION is unchanged (onUpgrade stays a no-op).
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_voip_msg_thread ON $TABLE_MESSAGES(thread_key)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // Version-stable safety net only: DB_VERSION stays pinned, so
            // no upgrade step is tied to a version bump. The additive
            // merged_conv_seq table is created lazily/idempotently on the
            // write path (see assignMergedConversationSeqs); this harmless
            // IF NOT EXISTS keeps any framework-driven upgrade callback
            // from ever leaving the table missing.
            db.execSQL(CONVERSATION_SEQ_SCHEMA)
        }

        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // Short-lived builds briefly shipped a higher DB_VERSION for
            // this same additive table. Reopening such a file at the
            // pinned version must not throw or drop anything: the only
            // schema difference is merged_conv_seq, which the pinned
            // code creates/uses identically (lazily, IF NOT EXISTS).
            db.execSQL(CONVERSATION_SEQ_SCHEMA)
        }
    }

    companion object {
        private const val TAG = "EvenStevenMessages"

        internal fun cursorKey(accountId: String, scope: String): String =
            if (scope.isEmpty()) "cursor:$accountId" else "cursor:$scope:$accountId"

        private const val DB_NAME = "evensteven_voip_messages.db"
        private const val DB_VERSION = 1
        private const val TABLE_MESSAGES = "voip_messages"

        /**
         * `copy_id` pairs the two copies of a short text ([SmsCopies]): NULL = nothing known,
         * [COPY_EXPECTED] = a mailbox text whose SIP copy may still come, else the id of the
         * second copy, which has no row of its own.
         */
        internal const val ADD_COPY_COLUMN = "ALTER TABLE $TABLE_MESSAGES ADD COLUMN copy_id TEXT"
        internal const val COPY_EXPECTED = ""
        private const val COPY_WHERE = "account_id = ? AND direction = 'INCOMING' AND timestamp_ms BETWEEN CAST(? AS INTEGER) AND CAST(? AS INTEGER)"
        internal const val UNPAIRED_SIP = "$COPY_WHERE AND transport = 'SIP_SIMPLE' AND copy_id IS NULL"
        internal const val UNPAIRED_MAILBOX = "$COPY_WHERE AND transport = 'VOIP_SMS_GATEWAY' AND copy_id = ''"
        internal const val PAIRED_WITH = "account_id = ? AND copy_id = ?"

        private const val TABLE_CONVERSATION_SEQ = "merged_conv_seq"

        /** Early engine callbacks held for a row insert; bounded on purpose. */
        private const val MAX_PENDING_STATUS_UPDATES = 64

        // #609 merged ordering (conversations): one persisted unified seq
        // per (source, source_id) last-message identity. `seq`
        // AUTOINCREMENT never reuses a value, so assignment order alone
        // defines the merged order and pruning cannot resurrect an old
        // seq for a different conversation.
        private val CONVERSATION_SEQ_SCHEMA = """
            CREATE TABLE IF NOT EXISTS $TABLE_CONVERSATION_SEQ (
                source TEXT NOT NULL,
                source_id TEXT NOT NULL,
                seq INTEGER PRIMARY KEY AUTOINCREMENT,
                UNIQUE(source, source_id)
            )
        """.trimIndent()

        // Threading policy lives in :core-messaging (#18); these wrappers keep
        // existing callers and the stored thread-key format unchanged.
        fun normalizeRemoteAddress(raw: String): String =
            VoipMessageThreading.normalizeRemoteAddress(raw)

        fun canonicalizeRemoteAddress(raw: String, defaultDomain: String = ""): String =
            VoipMessageThreading.canonicalizeRemoteAddress(raw, defaultDomain)

        fun threadKeyOf(accountId: String, remoteAddress: String, defaultDomain: String = ""): String =
            VoipMessageThreading.threadKeyOf(accountId, remoteAddress, defaultDomain)

        fun isValidSipMessageTarget(raw: String): Boolean =
            VoipMessageThreading.isValidSipMessageTarget(raw)
    }
}
