package org.evensteven.phone.eventlog.messages

import android.database.sqlite.SQLiteDatabaseCorruptException
import net.zetetic.database.sqlcipher.SQLiteNotADatabaseException
import org.evensteven.phone.eventlog.KeyLoad

/** Outcome of opening the encrypted message store; Android-free for tests (#946). */
sealed interface MessagesOpenResult<out D> {
    class Ready<D>(val database: D) : MessagesOpenResult<D>

    /** Lasting key loss or damaged file: set aside, sticky until reset. */
    class Quarantined(val reason: String) : MessagesOpenResult<Nothing>

    /** Keystore or library failure: refuse writes in this process, touch nothing. */
    class Unavailable(val cause: Throwable) : MessagesOpenResult<Nothing>
}

fun <D> openMessagesStore(
    loadKey: () -> KeyLoad,
    openDatabase: (ByteArray) -> D,
    isDamaged: (Exception) -> Boolean = ::isDamagedDatabase,
): MessagesOpenResult<D> = try {
    when (val key = loadKey()) {
        is KeyLoad.Ready -> try {
            MessagesOpenResult.Ready(openDatabase(key.passphrase))
        } catch (e: Exception) {
            // Disk full, I/O error, locked or cannot-open pass; only damage is lasting.
            if (!isDamaged(e)) throw e
            MessagesOpenResult.Quarantined("open_failed type=${e.javaClass.simpleName}")
        }
        is KeyLoad.Quarantined -> MessagesOpenResult.Quarantined("key_unavailable reason=${key.reason}")
    }
} catch (e: Exception) {
    MessagesOpenResult.Unavailable(e)
} catch (e: LinkageError) {
    // System.loadLibrary("sqlcipher") throws an Error, not an Exception.
    MessagesOpenResult.Unavailable(e)
}

/** SQLite NOTADB (wrong key or not a database) or CORRUPT. */
private fun isDamagedDatabase(e: Exception): Boolean =
    e is SQLiteNotADatabaseException || e is SQLiteDatabaseCorruptException
