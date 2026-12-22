package org.evensteven.phone.eventlog

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Sets a database whose key was lost aside instead of deleting it.
 *
 * Steve's #851 rule: a lost key must end in a clear state, never a silent
 * wipe. The `-wal`/`-shm` companions are moved with the main file so a later
 * recovery attempt (or a forensic look by support) sees one consistent set.
 * Deletion happens only from the explicit reset path.
 */
internal object EventLogQuarantine {
    fun setAside(context: Context, nowWallMs: Long): List<File> {
        val database = context.getDatabasePath(EventLogDatabase.FILE_NAME)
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
        val database = context.getDatabasePath(EventLogDatabase.FILE_NAME)
        database.parentFile?.listFiles()
            ?.filter { it.name.startsWith("${database.name}.quarantine-") }
            ?.forEach { it.delete() }
    }

    private val COMPANIONS = listOf("", "-wal", "-shm")
}
