package org.evensteven.phone.data

import java.io.File

/**
 * Moves the old plaintext history into the encrypted store and then removes the
 * old files. Every step can be interrupted and simply runs again at the next start:
 * 1. copy, verify and set [FLAG_IMPORTED] in one transaction;
 * 2. force that transaction onto the disk;
 * 3. delete the old files, and force the deletion onto the disk;
 * 4. clear the flag.
 * With the flag set, the old file is a leftover to delete, never to import
 * twice. A failure keeps the old file; new calls are still recorded.
 *
 * Pure JVM (the platform calls are in [Platform]) so interruptions are tested
 * against real SQLite.
 */
class LegacyCallHistoryMove(
    private val directory: File,
    private val store: ImportSql,
    private val platform: Platform,
) {
    interface Platform {
        /** Runs [block] in one write transaction; anything thrown rolls it back. */
        fun transaction(block: () -> Unit)

        fun readOld(file: File, block: (ImportSql) -> Unit)

        /** Syncs all committed transactions to disk, or throws. */
        fun syncStore()

        /** Syncs the deletion of files in [directory] to disk, or throws. */
        fun syncDirectory(directory: File)

        /** [message] never contains row data. */
        fun log(message: String)
    }

    /** False: the old history is still waiting and the user must be told. */
    fun run(): Boolean {
        try {
            if (LegacyCallHistoryFiles.files(directory).isEmpty() && !hasFlag(FLAG_IMPORTED)) return true
            platform.transaction {
                // Looked up under the write lock: another process may have just finished.
                val old = LegacyCallHistoryFiles.main(directory)
                if (!hasFlag(FLAG_IMPORTED) && old.exists()) {
                    platform.readOld(old) { legacy ->
                        val rows = LegacyCallHistoryImport.run(legacy, store, skipCalls = hasFlag(FLAG_SKIP_CALLS))
                        platform.log("old call history copied and verified, rows: $rows")
                    }
                    setFlag(FLAG_IMPORTED)
                }
            }
        } catch (e: Throwable) {
            // Errors too: running out of memory must not hide the old history silently.
            // Only our own messages are free of row data.
            val reason = (e as? LegacyImportException)?.message ?: e.javaClass.simpleName
            platform.log("old call history NOT imported ($reason); old file kept, next try at next start")
            return false
        }
        try {
            // In WAL mode a commit can still be lost with the power. Only when
            // it is on disk may the original go.
            platform.syncStore()
            LegacyCallHistoryFiles.delete(directory)
            check(LegacyCallHistoryFiles.files(directory).isEmpty()) { "old file not deleted" }
            // Or a power loss could bring the old file back without the flag: a second import.
            platform.syncDirectory(directory)
            store.exec("DELETE FROM legacy_import_state")
            platform.log("old plaintext call-history files removed")
        } catch (e: Throwable) {
            platform.log("old call history is imported, but its files may remain (${e.javaClass.simpleName}); retry at next start")
        }
        return true
    }

    /**
     * The user cleared the call history. If the old file is still waiting, its
     * calls must not come back with a later import. Call inside the clearing
     * transaction.
     */
    fun onCallHistoryCleared() {
        if (LegacyCallHistoryFiles.main(directory).exists()) setFlag(FLAG_SKIP_CALLS)
    }

    private fun hasFlag(flag: String): Boolean {
        var found = false
        store.forEachRow("SELECT flag FROM legacy_import_state") { if (it[0] == flag) found = true }
        return found
    }

    private fun setFlag(flag: String) =
        store.exec("INSERT OR IGNORE INTO legacy_import_state (flag) VALUES (?)", flag)

    private companion object {
        const val FLAG_IMPORTED = "imported"
        const val FLAG_SKIP_CALLS = "skip_calls"
    }
}
