package org.evensteven.phone.data

import java.io.File

/**
 * The pre-#851 plaintext call-history database (`evensteven.db`) and its
 * SQLite companions.
 *
 * Steve's no-backwards-compatibility decision (21 Dec): old data is NOT
 * imported and old files are NOT read. This helper only removes them, and
 * only after the encrypted store has opened successfully (the caller
 * sequences that), so a failed open never destroys the only copy. Reason for
 * deletion rather than leaving them: they hold plaintext numbers, names,
 * labels and transcript text; leaving them would keep personal data readable
 * on disk forever.
 *
 * Pure JVM (takes a directory) so the deletion policy is unit-tested.
 */
object LegacyCallHistoryFiles {
    const val LEGACY_DB_NAME = "evensteven.db"

    private val COMPANIONS = listOf("", "-wal", "-shm", "-journal")

    /** Existing legacy files under [databasesDir], main file first. */
    fun files(databasesDir: File): List<File> =
        COMPANIONS.map { File(databasesDir, LEGACY_DB_NAME + it) }.filter { it.exists() }

    /** Deletes every legacy file; returns the names actually deleted. */
    fun delete(databasesDir: File): List<String> =
        files(databasesDir).mapNotNull { file ->
            if (file.delete()) file.name else null
        }
}
