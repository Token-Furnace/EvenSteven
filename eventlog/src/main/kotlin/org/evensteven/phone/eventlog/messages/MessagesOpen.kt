package org.evensteven.phone.eventlog.messages

import org.evensteven.phone.eventlog.KeyLoad

/** Outcome of opening the encrypted message store; Android-free for tests (#946). */
sealed interface MessagesOpenResult<out D> {
    class Ready<D>(val database: D) : MessagesOpenResult<D>

    /** Lasting key loss or unreadable file: set aside, sticky until reset. */
    class Quarantined(val reason: String) : MessagesOpenResult<Nothing>

    /** Keystore or library failure: refuse writes in this process, touch nothing. */
    class Unavailable(val cause: Throwable) : MessagesOpenResult<Nothing>
}

fun <D> openMessagesStore(
    loadKey: () -> KeyLoad,
    openDatabase: (ByteArray) -> D,
): MessagesOpenResult<D> = try {
    when (val key = loadKey()) {
        is KeyLoad.Ready -> try {
            MessagesOpenResult.Ready(openDatabase(key.passphrase))
        } catch (e: Exception) {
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
