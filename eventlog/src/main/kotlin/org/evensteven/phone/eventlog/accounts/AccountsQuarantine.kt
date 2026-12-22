package org.evensteven.phone.eventlog.accounts

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Sets the SIP-accounts database aside when its key is lost (#851 step 3),
 * following the event-log quarantine pattern: never a silent wipe. The
 * `-wal`/`-shm` companions move with the main file so a later recovery
 * attempt sees one consistent set. Deletion happens only from the explicit
 * reset path.
 */
internal object AccountsQuarantine {
    fun setAside(context: Context, nowWallMs: Long): List<File> {
        val database = SipAccountsDatabase.databaseFile(context)
        val stamp = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(nowWallMs))
        val moved = mutableListOf<File>()
        for (suffix in COMPANIONS) {
            val source = File(database.path + suffix)
            if (!source.exists()) continue
            val target = File(source.parentFile, "${database.name}.quarantine-$stamp$suffix")
            if (source.renameTo(target)) moved += target
        }
        return moved
    }

    /** Explicit reset only: removes every set-aside copy of this database. */
    fun deleteSetAside(context: Context) {
        val database = SipAccountsDatabase.databaseFile(context)
        database.parentFile?.listFiles()
            ?.filter { it.name.startsWith("${database.name}.quarantine-") }
            ?.forEach { it.delete() }
    }

    private val COMPANIONS = listOf("", "-wal", "-shm")
}
