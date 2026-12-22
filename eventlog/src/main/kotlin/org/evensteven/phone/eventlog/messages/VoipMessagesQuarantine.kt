package org.evensteven.phone.eventlog.messages

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Sets an encrypted message database whose key was lost aside instead of
 * deleting it (same rule as the event log: a lost key ends in a clear,
 * recoverable state, never a silent wipe).
 *
 * The `-wal`/`-shm` companions move with the main file so a later recovery
 * attempt sees one consistent set. The explicit reset
 * ([VoipMessagesKeyManager.reset]) renames them again; nothing deletes them.
 */
object VoipMessagesQuarantine {

    private const val TAG = "VoipMessages"
    private val COMPANIONS = listOf("", "-wal", "-shm")

    private fun setAsideFiles(context: Context): List<File> {
        val database = VoipMessagesDatabase.databaseFile(context)
        return database.parentFile?.listFiles()
            ?.filter { it.name.startsWith("${database.name}.quarantine-") }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    fun hasSetAside(context: Context): Boolean = setAsideFiles(context).isNotEmpty()

    /** Renames db + wal + shm with a UTC timestamp; returns the moved files. */
    fun setAside(context: Context, nowWallMs: Long): List<File> {
        val database = VoipMessagesDatabase.databaseFile(context)
        val stamp = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(nowWallMs))
        val moved = mutableListOf<File>()
        for (suffix in COMPANIONS) {
            val source = File(database.path + suffix)
            if (!source.exists()) continue
            val target = File(source.parentFile, "${database.name}.quarantine-$stamp$suffix")
            if (source.renameTo(target)) {
                moved += target
            } else {
                // Category only: the quarantine marker keeps the store closed
                // on the next launch, so a failed rename cannot loop into a
                // fresh database.
                Log.w(TAG, "quarantine rename failed suffix=${suffix.ifEmpty { "db" }}")
            }
        }
        return moved
    }

    /**
     * Explicit reset only: renames the set-aside copies so that they no longer
     * block a new database. Throws when one cannot be renamed.
     */
    fun keepSetAside(context: Context, stamp: Long) {
        // A file whose earlier rename failed must not be opened with the new key.
        setAside(context, stamp)
        check(!VoipMessagesDatabase.databaseFile(context).exists()) { "could not move the damaged database" }
        setAsideFiles(context).forEach {
            check(it.renameTo(File(it.parentFile, "kept-$stamp-${it.name}"))) { "could not keep a set-aside file" }
        }
    }
}
