package org.evensteven.phone.eventlog.messages

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.concurrent.Callable

/**
 * Carries the old plaintext message database over into the encrypted store
 * (#851; Steve, 22 December 2026: "carryover is fine").
 *
 * The caller runs [copy] and [flush], opens the encrypted store a second time, runs [verify] there
 * and only then [retire]. Until [retire] the old file is only read, so a crash,
 * a full disk or a Keystore failure at any point leaves it for the next start.
 * A repeated [copy] adds nothing twice, because message ids are primary keys.
 *
 * Pictures (`files/provider_media`) are found by message id. The ids do not
 * change, so the pictures stay where they are and nothing here touches them.
 */
object LegacyMessagesImport {
    const val FILE_NAME = "evensteven_voip_messages.db"
    private const val RETIRED = ".imported"
    private val COMPANIONS = listOf("-wal", "-shm", "-journal")

    fun oldFile(context: Context): File = context.getDatabasePath(FILE_NAME)

    /**
     * Copies messages and conversation order in one transaction and compares them
     * before the commit. Order is the rowid (#609). Old rows go before the rows
     * already here, or after them when [append] is set: a file that appears after
     * an earlier import was written by an older app version after a rollback.
     * A row whose id is already here is not changed. Returns the ids it added.
     */
    fun copy(old: File, store: VoipMessagesDatabase, append: Boolean): Set<String> = withOld(old) { source ->
        store.runInTransaction(Callable {
            val added = HashSet<String>()
            val target = store.openHelper.writableDatabase
            fun range(sql: String): LongRange? = target.query(sql).use {
                if (it.moveToFirst() && !it.isNull(0)) it.getLong(0)..it.getLong(1) else null
            }

            val rowShift = shift(
                range("SELECT MIN(rowid), MAX(rowid) FROM voip_messages"),
                if (source.hasTable("voip_messages")) source.range("SELECT MIN(rowid), MAX(rowid) FROM voip_messages") else null,
                append,
            )
            val dao = store.voipMessageDao()
            source.messages { rowId, row ->
                if (dao.byId(row.id) == null) {
                    target.execSQL(
                        "INSERT INTO voip_messages (rowid, id, thread_key, account_id, remote_address, " +
                            "remote_display_name, body, direction, status, transport, timestamp_ms, is_read, " +
                            "error_detail, send_attempt_started, copy_id, announced) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        arrayOf<Any?>(
                            rowId + rowShift, row.id, row.threadKey, row.accountId, row.remoteAddress,
                            row.remoteDisplayName, row.body, row.direction, row.status, row.transport,
                            row.timestampMs, row.isRead, row.errorDetail, row.sendAttemptStarted, row.copyId,
                            row.announced,
                        ),
                    )
                    check(dao.byId(row.id) == row) { "an imported message does not read back" }
                    added += row.id
                }
            }

            if (source.hasTable("merged_conv_seq")) {
                val seqShift = shift(
                    range("SELECT MIN(seq), MAX(seq) FROM merged_conv_seq"),
                    source.range("SELECT MIN(seq), MAX(seq) FROM merged_conv_seq"),
                    append,
                )
                source.rawQuery("SELECT seq, source, source_id FROM merged_conv_seq ORDER BY seq", null).use {
                    while (it.moveToNext()) {
                        // Not the DAO: Room gives a zero seq a new number. The old number
                        // replaces one that was handed out while the import was pending; after
                        // an earlier import the numbers in use stay.
                        target.execSQL(
                            "INSERT OR ${if (append) "IGNORE" else "REPLACE"} INTO merged_conv_seq " +
                                "(seq, source, source_id) VALUES (?,?,?)",
                            arrayOf<Any>(it.getLong(0) + seqShift, it.getString(1), it.getString(2)),
                        )
                    }
                }
            }
            added
        })
    }

    /** Moves the copy out of the write-ahead log and onto the disk, before anything old may go. */
    fun flush(store: VoipMessagesDatabase) {
        store.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use {
            check(it.moveToFirst() && it.getInt(0) == 0) { "checkpoint did not finish" }
        }
    }

    /** Throws unless every old message is in the newly opened [store], and those in [added] are identical. */
    fun verify(old: File, store: VoipMessagesDatabase, added: Set<String>) = withOld(old) { source ->
        val dao = store.voipMessageDao()
        source.messages { _, row ->
            val stored = checkNotNull(dao.byId(row.id)) { "an old message is missing" }
            check(row.id !in added || stored == row) { "an old message differs" }
        }
    }

    /** Changes when an older app version writes to the old file again. */
    fun stamp(old: File): String = "${old.length()}:${old.lastModified()}:${File(old.path + "-wal").length()}"

    /**
     * Removes the old plaintext database after [verify]. The rename is one step:
     * a file under the old name always still needs an import, and one under the
     * retired name never does.
     */
    fun retire(old: File): Boolean {
        val retired = File(old.path + RETIRED)
        if (!old.renameTo(retired)) return false
        removeRetired(old)
        return true
    }

    /** Finishes a [retire] that was interrupted; does nothing otherwise. */
    fun removeRetired(old: File) {
        val retired = File(old.path + RETIRED)
        if (!retired.exists()) return
        // With a new old-name file (rollback), the companions belong to that file.
        if (!old.exists()) COMPANIONS.forEach { File(old.path + it).delete() }
        retired.delete()
    }

    /** What to add to the incoming order numbers so that they do not meet the present ones. */
    internal fun shift(present: LongRange?, incoming: LongRange?, append: Boolean): Long = when {
        present == null || incoming == null -> 0
        append -> present.last - incoming.first + 1
        else -> present.first - incoming.last - 1
    }

    private fun <T> withOld(old: File, block: (SQLiteDatabase) -> T): T {
        // Not read-only: after a crash SQLite must first replay the old file's own log.
        // The empty handler matters: Android's default one deletes a damaged database.
        val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        return SQLiteDatabase.openDatabase(old.path, null, flags) { }.use(block)
    }

    private fun SQLiteDatabase.hasTable(name: String): Boolean =
        rawQuery("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf(name)).use { it.moveToFirst() }

    private fun SQLiteDatabase.hasColumn(table: String, column: String): Boolean =
        rawQuery("PRAGMA table_info($table)", null).use { info ->
            val name = info.getColumnIndexOrThrow("name")
            generateSequence { if (info.moveToNext()) info.getString(name) else null }.any { it == column }
        }

    private fun SQLiteDatabase.range(sql: String): LongRange? = rawQuery(sql, null).use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0)..it.getLong(1) else null
    }

    private fun SQLiteDatabase.messages(each: (Long, VoipMessageRow) -> Unit) {
        // The old app creates its table with the file; without it there was never a message.
        if (!hasTable("voip_messages")) return
        // Without this mark a send that broke off could go out twice. Only the last plaintext versions have it.
        val mark = if (hasColumn("voip_messages", "send_attempt_started")) "send_attempt_started" else "0"
        // Without this the other copy of a short text would be shown as a new one.
        val copy = if (hasColumn("voip_messages", "copy_id")) "copy_id" else "NULL"
        rawQuery(
            "SELECT rowid, id, thread_key, account_id, remote_address, remote_display_name, body, direction, " +
                "status, transport, timestamp_ms, is_read, error_detail, $mark, $copy FROM voip_messages ORDER BY rowid",
            null,
        ).use {
            while (it.moveToNext()) {
                each(
                    it.getLong(0),
                    VoipMessageRow(
                        id = it.getString(1),
                        threadKey = it.getString(2),
                        accountId = it.getString(3),
                        remoteAddress = it.getString(4),
                        remoteDisplayName = it.getString(5),
                        body = it.getString(6),
                        direction = it.getString(7),
                        status = it.getString(8),
                        transport = it.getString(9),
                        timestampMs = it.getLong(10),
                        isRead = it.getInt(11),
                        errorDetail = it.getString(12),
                        sendAttemptStarted = it.getInt(13),
                        copyId = it.getString(14),
                        // #950: texts of an older app were announced by its own intake; never re-notice history.
                        announced = 1,
                    ),
                )
            }
        }
    }
}
