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
 *
 * The file is resolved through [EventLogDatabase.databaseFile] - the SAME
 * source that creates the database. Resolving it from `Context.getDatabasePath`
 * looked at `databases/eventlog.db`, a path that never exists, so quarantine
 * silently moved nothing (#865 review finding).
 */
internal object EventLogQuarantine {
    fun setAside(context: Context, nowWallMs: Long): List<File> =
        setAside(EventLogDatabase.databaseFile(context), nowWallMs)

    /** Explicit reset only: removes every set-aside copy of this database. */
    fun deleteSetAside(context: Context) =
        deleteSetAside(EventLogDatabase.databaseFile(context))

    fun hasSetAside(context: Context): Boolean =
        hasSetAside(EventLogDatabase.databaseFile(context))

    internal fun hasSetAside(database: File): Boolean =
        setAsideFiles(database).isNotEmpty()

    /** Renames db + wal + shm with a UTC timestamp; returns the moved files. */
    internal fun setAside(database: File, nowWallMs: Long): List<File> {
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

    internal fun deleteSetAside(database: File) {
        setAsideFiles(database).forEach { it.delete() }
    }

    internal fun setAsideFiles(database: File): List<File> =
        database.parentFile?.listFiles()
            ?.filter { it.name.startsWith("${database.name}.quarantine-") }
            ?.sortedBy { it.name }
            ?: emptyList()

    private val COMPANIONS = listOf("", "-wal", "-shm")
}
