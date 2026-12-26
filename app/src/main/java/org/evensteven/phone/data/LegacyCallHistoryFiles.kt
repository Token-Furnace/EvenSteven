package org.evensteven.phone.data

import java.io.File

/**
 * The pre-#851 plaintext call-history database (`evensteven.db`) and its
 * SQLite companions.
 *
 * [CallHistoryStore] imports them and deletes them only after the import is
 * verified and on disk. They must go then: they hold plaintext numbers, names,
 * labels and transcript text.
 *
 * Pure JVM (takes a directory) so the deletion policy is unit-tested.
 */
object LegacyCallHistoryFiles {
    const val LEGACY_DB_NAME = "evensteven.db"

    private val COMPANIONS = listOf("", "-wal", "-shm", "-journal")

    fun main(databasesDir: File): File = File(databasesDir, LEGACY_DB_NAME)

    /** Existing legacy files under [databasesDir], main file first. */
    fun files(databasesDir: File): List<File> =
        COMPANIONS.map { File(databasesDir, LEGACY_DB_NAME + it) }.filter { it.exists() }

    /** Deletes every legacy file; returns the names actually deleted. */
    fun delete(databasesDir: File): List<String> =
        files(databasesDir).mapNotNull { file ->
            if (file.delete()) file.name else null
        }
}
