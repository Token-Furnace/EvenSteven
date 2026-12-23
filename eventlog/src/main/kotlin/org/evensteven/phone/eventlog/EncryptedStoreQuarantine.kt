package org.evensteven.phone.eventlog

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Sets aside a database whose key was lost instead of deleting it.
 *
 * Steve's #851 rule: a lost key must end in a clear state, never a silent
 * wipe. The `-wal`/`-shm`/`-journal` companions are moved with the main file,
 * so a later recovery attempt (or a forensic look by support) sees one
 * consistent set. Deletion happens only from an explicit reset path.
 *
 * Shared by every encrypted store: the caller passes the real database file
 * (all stores live under `noBackupFilesDir`, not the backed-up databases dir).
 */
object EncryptedStoreQuarantine {
    fun setAside(databaseFile: File, nowWallMs: Long): List<File> {
        val stamp = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(nowWallMs))
        val moved = mutableListOf<File>()
        for (suffix in COMPANIONS) {
            val source = File(databaseFile.path + suffix)
            if (!source.exists()) continue
            val target = File(source.parentFile, "${databaseFile.name}.quarantine-$stamp$suffix")
            if (source.renameTo(target)) moved += target
        }
        return moved
    }

    /** Explicit reset only: removes every set-aside copy of this database. */
    fun deleteSetAside(databaseFile: File) {
        setAsideFiles(databaseFile).forEach { it.delete() }
    }

    fun hasSetAside(databaseFile: File): Boolean = setAsideFiles(databaseFile).isNotEmpty()

    fun setAsideFiles(databaseFile: File): List<File> =
        databaseFile.parentFile?.listFiles()
            ?.filter { it.name.startsWith("${databaseFile.name}.quarantine-") }
            ?.sortedBy { it.name }
            ?: emptyList()

    private val COMPANIONS = listOf("", "-wal", "-shm", "-journal")
}
