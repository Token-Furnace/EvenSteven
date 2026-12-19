package org.evensteven.phone.messaging

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import java.util.UUID

/**
 * Local-only SQLite store for SIP MESSAGE (Asterisk/PBX) and VoIP SMS conversations.
 * 100% offline/local, zero GMS, zero cloud sync.
 */
class VoipMessageRepository(context: Context) {

    private val dbHelper = MessageDbHelper(context.applicationContext)
    private val providerPrefs = context.applicationContext.getSharedPreferences("provider_messages", Context.MODE_PRIVATE)

    private val _conversations = MutableStateFlow<List<VoipConversation>>(emptyList())
    val conversations: StateFlow<List<VoipConversation>> = _conversations.asStateFlow()

    private val _totalUnreadCount = MutableStateFlow(0)
    val totalUnreadCount: StateFlow<Int> = _totalUnreadCount.asStateFlow()

    /** Monotonic revision counter incremented on any DB change so open chat threads refresh immediately. */
    private val _messagesVersion = MutableStateFlow(0L)
    val messagesVersion: StateFlow<Long> = _messagesVersion.asStateFlow()

    init {
        refreshConversations()
    }

    fun recordIncoming(
        accountId: String,
        remoteAddress: String,
        remoteDisplayName: String,
        body: String,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
        externalId: String = "",
        timestampMs: Long = System.currentTimeMillis(),
        isRead: Boolean = false
    ): VoipMessage {
        val cleanRemote = normalizeRemoteAddress(remoteAddress)
        val msg = VoipMessage(
            id = externalId.ifBlank { UUID.randomUUID().toString() },
            threadKey = threadKeyOf(accountId, cleanRemote),
            accountId = accountId,
            remoteAddress = cleanRemote,
            remoteDisplayName = remoteDisplayName.trim().ifBlank { cleanRemote },
            body = body,
            direction = VoipMessageDirection.INCOMING,
            status = VoipMessageStatus.RECEIVED,
            transport = transport,
            timestampMs = timestampMs,
            isRead = isRead
        )
        insertOrReplace(msg)
        refreshConversations()
        return msg
    }

    fun recordOutgoing(
        accountId: String,
        remoteAddress: String,
        remoteDisplayName: String,
        body: String,
        status: VoipMessageStatus = VoipMessageStatus.SENDING,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
        externalId: String = "",
        errorDetail: String = ""
    ): VoipMessage {
        val cleanRemote = normalizeRemoteAddress(remoteAddress)
        val msg = VoipMessage(
            id = externalId.ifBlank { UUID.randomUUID().toString() },
            threadKey = threadKeyOf(accountId, cleanRemote),
            accountId = accountId,
            remoteAddress = cleanRemote,
            remoteDisplayName = remoteDisplayName.trim().ifBlank { cleanRemote },
            body = body,
            direction = VoipMessageDirection.OUTGOING,
            status = status,
            transport = transport,
            timestampMs = System.currentTimeMillis(),
            isRead = true,
            errorDetail = errorDetail
        )
        insertOrReplace(msg)
        refreshConversations()
        return msg
    }

    fun updateStatus(messageId: String, status: VoipMessageStatus, errorDetail: String = "") {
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
        refreshConversations()
    }

    fun markThreadRead(threadKey: String) {
        val values = ContentValues().apply { put("is_read", 1) }
        dbHelper.writableDatabase.update(
            TABLE_MESSAGES,
            values,
            "thread_key = ? AND is_read = 0",
            arrayOf(threadKey)
        )
        refreshConversations()
    }

    fun getMessagesForThread(threadKey: String, limit: Int = 200): List<VoipMessage> =
        queryMessages("thread_key = ?", arrayOf(threadKey), limit).asReversed()

    fun getMessage(messageId: String): VoipMessage? = queryMessages("id = ?", arrayOf(messageId), 1).firstOrNull()

    /** Oldest first. */
    fun getMessagesByStatus(accountId: String, status: VoipMessageStatus): List<VoipMessage> =
        queryMessages("account_id = ? AND status = ?", arrayOf(accountId, status.name), 200).asReversed()

    /** Addresses already used on this line, latest first. */
    fun remoteAddresses(accountId: String): List<String> =
        _conversations.value.filter { it.accountId == accountId }.map { it.remoteAddress }

    /** How far this line has read its provider's message service ("" = never). */
    fun providerCursor(accountId: String): String = providerPrefs.getString("cursor:$accountId", "").orEmpty()

    fun saveProviderCursor(accountId: String, cursor: String) {
        providerPrefs.edit().putString("cursor:$accountId", cursor).apply()
    }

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
            "timestamp_ms DESC",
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

    fun deleteMessage(messageId: String) {
        dbHelper.writableDatabase.delete(TABLE_MESSAGES, "id = ?", arrayOf(messageId))
        refreshConversations()
    }

    fun deleteThread(threadKey: String) {
        dbHelper.writableDatabase.delete(TABLE_MESSAGES, "thread_key = ?", arrayOf(threadKey))
        refreshConversations()
    }

    /**
     * Merges any legacy split threads (e.g. bare "100" vs "100@pbx.local") into one canonical
     * thread per (accountId, user@domain) so sent and received messages always stay together.
     */
    fun migrateThreadsForAccountDomain(accountId: String, accountDomain: String) {
        val cleanDomain = accountDomain.trim().lowercase().substringBefore(':')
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

        val sql = """
            SELECT m.thread_key, m.account_id, m.remote_address, m.remote_display_name,
                   m.body, m.timestamp_ms, m.transport,
                   (SELECT COUNT(*) FROM $TABLE_MESSAGES u WHERE u.thread_key = m.thread_key AND u.is_read = 0) AS unread_cnt
            FROM $TABLE_MESSAGES m
            INNER JOIN (
                SELECT thread_key, MAX(timestamp_ms) AS max_ts
                FROM $TABLE_MESSAGES
                GROUP BY thread_key
            ) latest ON m.thread_key = latest.thread_key AND m.timestamp_ms = latest.max_ts
            GROUP BY m.thread_key
            ORDER BY m.timestamp_ms DESC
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
                        }.getOrDefault(VoipMessageTransport.SIP_SIMPLE)
                    )
                )
            }
        }
        _conversations.value = list
        _totalUnreadCount.value = unreadTotal
        _messagesVersion.value = _messagesVersion.value + 1L
    }

    private fun insertOrReplace(msg: VoipMessage) {
        val values = toContentValues(VoipMessageRecordMapper.toRecord(msg))
        dbHelper.writableDatabase.insertWithOnConflict(
            TABLE_MESSAGES,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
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
                    error_detail TEXT NOT NULL DEFAULT ''
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX idx_voip_msg_thread_ts ON $TABLE_MESSAGES(thread_key, timestamp_ms)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    companion object {
        private const val DB_NAME = "evensteven_voip_messages.db"
        private const val DB_VERSION = 1
        private const val TABLE_MESSAGES = "voip_messages"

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
