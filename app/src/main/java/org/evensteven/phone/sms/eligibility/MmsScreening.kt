package org.evensteven.phone.sms.eligibility

import android.content.ContentValues
import android.content.Context
import org.evensteven.phone.messaging.screenIncomingInternetText
import org.evensteven.phone.screening.ScreeningOutcome
import org.evensteven.phone.telecom.homeCountry

/** Folder and alert chosen at arrival. The MMS provider owns the original media and retry identifiers. */
internal data class MmsScreening(val blocked: Boolean = false, val warning: String? = null) {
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

    private inline fun <T> withTable(context: Context, action: (android.database.sqlite.SQLiteDatabase) -> T): T =
        AndroidSmsProofDatabase(context).use {
            val db = it.writableDatabase
            db.execSQL("CREATE TABLE IF NOT EXISTS screened_mms (id INTEGER PRIMARY KEY, sub INTEGER NOT NULL, tid TEXT NOT NULL, blocked INTEGER NOT NULL, warning TEXT)")
            action(db)
        }

    fun entries(context: Context, row: Long? = null): Map<Long, Entry> = runCatching {
        withTable(context) { db ->
            db.query("screened_mms", arrayOf("id", "sub", "tid", "blocked", "warning"),
                if (row == null) null else "id=?", row?.let { arrayOf(it.toString()) }, null, null, null).use { q ->
                buildMap {
                    while (q.moveToNext()) put(q.getLong(0), Entry(q.getInt(1), q.getString(2), MmsScreening(q.getInt(3) != 0, q.getString(4))))
                }
            }
        }
    }.getOrDefault(emptyMap())

    fun save(context: Context, row: Long, sub: Int, tid: String, route: MmsScreening): Boolean = runCatching {
        withTable(context) { db ->
            db.replaceOrThrow("screened_mms", null, ContentValues().apply {
                put("id", row); put("sub", sub); put("tid", tid); put("blocked", if (route.blocked) 1 else 0); put("warning", route.warning)
            })
        } == row
    }.getOrDefault(false)

    fun forget(context: Context, rows: Collection<Long>) {
        if (rows.isEmpty()) return
        runCatching { withTable(context) { db ->
            rows.chunked(500).forEach { ids -> db.delete("screened_mms", "id IN (${ids.joinToString(",")})", null) }
        } }
    }
}
