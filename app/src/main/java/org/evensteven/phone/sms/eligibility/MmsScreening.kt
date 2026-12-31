package org.evensteven.phone.sms.eligibility

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.evensteven.phone.messaging.screenIncomingInternetText
import org.evensteven.phone.screening.ScreeningOutcome
import org.evensteven.phone.telecom.homeCountry

/** Folder and alert chosen at arrival. The MMS provider owns the original media and retry identifiers. */
internal data class MmsScreening(val blocked: Boolean = false, val warning: String? = null, val receivedAtMs: Long? = null) {
    companion object {
        val NORMAL = MmsScreening()

        fun forSender(context: Context, sub: Int, sender: String?): MmsScreening {
            if (sender == null || sender == MmsRules.UNKNOWN_SENDER) return NORMAL
            return runCatching {
                when (val result = screenIncomingInternetText(context, sender, region = homeCountry(context, sub))) {
                    is ScreeningOutcome.Reject, is ScreeningOutcome.SilentReject -> MmsScreening(blocked = true)
                    is ScreeningOutcome.AllowWithWarn -> MmsScreening(warning = result.listName)
                    else -> NORMAL
                }
            }.getOrDefault(NORMAL)
        }
    }
}

internal object MmsScreeningStore {
    data class Entry(val subscription: Int, val transaction: String, val route: MmsScreening) {
        fun forRow(sub: Int, tid: String?) =
            if (subscription == sub && transaction == tid) route else MmsScreening.NORMAL
    }

    fun createTable(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS screened_mms (id INTEGER PRIMARY KEY, sub INTEGER NOT NULL, tid TEXT NOT NULL, blocked INTEGER NOT NULL, warning TEXT, received_at INTEGER)")
    }

    fun migrateFromV1(db: SQLiteDatabase) {
        createTable(db)
        val hasReceivedAt = db.rawQuery("PRAGMA table_info(screened_mms)", null).use { q ->
            val name = q.getColumnIndexOrThrow("name")
            var found = false
            while (q.moveToNext()) if (q.getString(name) == "received_at") found = true
            found
        }
        if (!hasReceivedAt) db.execSQL("ALTER TABLE screened_mms ADD COLUMN received_at INTEGER")
    }

    fun entries(context: Context, row: Long? = null): Map<Long, Entry> = runCatching {
        AndroidSmsProofDatabase(context).use { helper ->
            val db = helper.writableDatabase
            db.query("screened_mms", arrayOf("id", "sub", "tid", "blocked", "warning", "received_at"),
                if (row == null) null else "id=?", row?.let { arrayOf(it.toString()) }, null, null, null).use { q ->
                buildMap {
                    while (q.moveToNext()) put(q.getLong(0), Entry(q.getInt(1), q.getString(2), MmsScreening(q.getInt(3) != 0, q.getString(4), if (q.isNull(5)) null else q.getLong(5))))
                }
            }
        }
    }.getOrDefault(emptyMap())

    fun save(context: Context, row: Long, sub: Int, tid: String, route: MmsScreening): Boolean = runCatching {
        AndroidSmsProofDatabase(context).use { helper ->
            val db = helper.writableDatabase
            db.replaceOrThrow("screened_mms", null, ContentValues().apply {
                put("id", row); put("sub", sub); put("tid", tid); put("blocked", if (route.blocked) 1 else 0); put("warning", route.warning)
                put("received_at", route.receivedAtMs ?: System.currentTimeMillis())
            })
        } == row
    }.getOrDefault(false)

    fun forget(context: Context, rows: Collection<Long>) {
        if (rows.isEmpty()) return
        runCatching { AndroidSmsProofDatabase(context).use { helper ->
            val db = helper.writableDatabase
            rows.chunked(500).forEach { ids -> db.delete("screened_mms", "id IN (${ids.joinToString(",")})", null) }
        } }
    }
}
