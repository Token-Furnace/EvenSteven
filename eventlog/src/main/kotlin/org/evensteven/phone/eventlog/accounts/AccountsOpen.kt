package org.evensteven.phone.eventlog.accounts

/** The key-material side of opening the accounts store; Android-free for tests (#947). */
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
): AccountsOpenResult<K, D> = try {
    val keys = createKeys()
    val exists = databaseExists()
    if (!exists && keys.wasOpened()) {
        AccountsOpenResult.Quarantined(keys, "database was opened before but is missing")
    } else {
        when (val load = keys.load(exists)) {
            is AccountsKeyLoad.Ready -> {
                val database = openDatabase(load.passphrase)
                keys.markOpened()
                AccountsOpenResult.Ready(keys, database)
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
