package org.evensteven.phone.eventlog.accounts

import android.database.sqlite.SQLiteDatabaseCorruptException
import net.zetetic.database.sqlcipher.SQLiteNotADatabaseException

/** The key-material side of opening the accounts store; needs no Context, for tests (#947). */
internal interface AccountsKeys {
    /** True once the database has been opened (or set aside): only then is a missing file a loss. */
    fun wasOpened(): Boolean

    fun markOpened()

    fun load(databaseExists: Boolean): AccountsKeyLoad
}

internal sealed interface AccountsOpenResult<out K, out D> {
    class Ready<K, D>(val keys: K, val database: D) : AccountsOpenResult<K, D>

    /** Lasting key or data loss: set the files aside. */
    class Quarantined<K>(val keys: K, val reason: String) : AccountsOpenResult<K, Nothing>

    /** Keystore, library or open failure: refuse writes in this process, touch nothing. */
    class Unavailable(val cause: Throwable) : AccountsOpenResult<Nothing, Nothing>
}

internal fun <K : AccountsKeys, D> openAccounts(
    createKeys: () -> K,
    databaseExists: () -> Boolean,
    openDatabase: (ByteArray) -> D,
    isDamaged: (Exception) -> Boolean = ::isDamagedDatabase,
): AccountsOpenResult<K, D> = try {
    val keys = createKeys()
    val exists = databaseExists()
    if (!exists && keys.wasOpened()) {
        AccountsOpenResult.Quarantined(keys, "database was opened before but is missing")
    } else {
        when (val load = keys.load(exists)) {
            is AccountsKeyLoad.Ready -> try {
                val database = openDatabase(load.passphrase)
                keys.markOpened()
                AccountsOpenResult.Ready(keys, database)
            } catch (e: Exception) {
                // Disk full, I/O error, locked or cannot-open pass; only damage is lasting.
                if (!isDamaged(e)) throw e
                AccountsOpenResult.Quarantined(keys, "open_failed type=${e.javaClass.simpleName}")
            }

            is AccountsKeyLoad.Quarantined -> AccountsOpenResult.Quarantined(keys, load.reason)
        }
    }
} catch (e: Exception) {
    AccountsOpenResult.Unavailable(e)
} catch (e: LinkageError) {
    // System.loadLibrary("sqlcipher") throws an Error, not an Exception.
    AccountsOpenResult.Unavailable(e)
}

/** SQLite NOTADB (wrong key or not a database) or CORRUPT. */
private fun isDamagedDatabase(e: Exception): Boolean =
    e is SQLiteNotADatabaseException || e is SQLiteDatabaseCorruptException
