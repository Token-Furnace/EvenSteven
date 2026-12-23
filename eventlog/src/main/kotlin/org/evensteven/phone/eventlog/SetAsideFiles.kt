package org.evensteven.phone.eventlog

import java.io.File

/**
 * The files of a database that could not be opened, renamed to `<name>.quarantine-<time>`.
 * Nothing here deletes a file.
 */
internal object SetAsideFiles {
    private val COMPANIONS = listOf("-shm", "-wal")

    /**
     * Puts the newest set-aside files back in place, for a key that works again. The main file
     * comes last: a main file without its `-wal` would open without its latest changes.
     * False when there is nothing to put back or a file could not be renamed.
     */
    fun restore(database: File): Boolean {
        val all = find(database)
        val main = all.lastOrNull { file -> COMPANIONS.none { file.name.endsWith(it) } }
        if (main == null && !database.exists()) return false
        val sources = COMPANIONS.map { suffix -> suffix to all.lastOrNull { it.name.endsWith(suffix) } } + ("" to main)
        return sources.all { (suffix, source) ->
            val target = File(database.path + suffix)
            source == null || target.exists() || source.renameTo(target)
        }
    }

    /**
     * Start fresh only: renames the set-aside files again, so that [restore] never mixes them
     * with a newer database. [stamp] also names their kept key. Throws when a file, also a
     * `-wal` or `-shm`, is still in the way of the new database.
     */
    fun keep(database: File, stamp: Long) {
        for (suffix in listOf("") + COMPANIONS) {
            check(!File(database.path + suffix).exists()) { "could not set the old database aside" }
        }
        find(database).forEach {
            check(it.renameTo(File(it.parentFile, "kept-$stamp-${it.name}"))) { "could not keep a set-aside file" }
        }
    }

    /** Oldest first. */
    fun find(database: File): List<File> =
        database.parentFile?.listFiles().orEmpty()
            .filter { it.name.startsWith("${database.name}.quarantine-") }
            .sortedBy { it.name }
}
