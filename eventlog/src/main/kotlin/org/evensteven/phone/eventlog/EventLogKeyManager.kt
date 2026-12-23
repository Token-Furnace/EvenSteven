package org.evensteven.phone.eventlog

import android.content.Context

/**
 * Android Keystore wrapper for the event-log SQLCipher database key.
 *
 * This is the event log's instance of the shared encrypted-store mechanism
 * ([EncryptedStoreKeyManager]): its own alias and prefs file, the same
 * AES-256-GCM wrapping and the same key-loss rule (quarantine, never a silent
 * reset). Other stores in the app construct their own [StoreKeySpec] with
 * their own alias - a lost key of one store never affects another.
 */
class EventLogKeyManager(context: Context) {
    private val delegate = EncryptedStoreKeyManager(
        context,
        StoreKeySpec(
            alias = KEY_ALIAS,
            prefsName = PREFS_NAME,
            wrappedKeyPref = PREF_WRAPPED_KEY,
            databaseFile = EventLogDatabase.databaseFile(context.applicationContext),
        ),
    )

    /** Loads the passphrase, creating fresh key material only on a true first run. */
    fun load(): KeyLoad = delegate.load()

    fun markQuarantined() = delegate.markQuarantined()

    /**
     * Explicit destructive reset (future "Clear event log" action): drops the
     * alias and the wrapped blob, then creates brand-new key material.
     * Callers must also delete/set aside the old database files.
     */
    fun reset(): ByteArray = delegate.reset()

    companion object {
        const val KEY_ALIAS = "evensteven_eventlog_key_v1"
        const val PREFS_NAME = "eventlog_key_store"
        const val PREF_WRAPPED_KEY = "wrapped_db_key_v1"
    }
}
