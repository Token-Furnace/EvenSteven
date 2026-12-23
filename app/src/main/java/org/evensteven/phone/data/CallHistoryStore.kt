package org.evensteven.phone.data

import android.content.Context
import android.util.Log
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper
import org.evensteven.phone.eventlog.EncryptedStoreKeyManager
import org.evensteven.phone.eventlog.EncryptedStoreQuarantine
import org.evensteven.phone.eventlog.KeyLoad
import org.evensteven.phone.eventlog.SqlCipherNative
import org.evensteven.phone.eventlog.StoreKeySpec
import java.io.File

/**
 * The encrypted call-history store (#851 step 3, store A): SQLCipher
 * whole-database encryption with a random key wrapped by AndroidKeyStore
 * AES-256-GCM - the same foundation as `:eventlog`, with its OWN key alias and
 * its OWN database file.
 *
 * Why its own file and alias instead of sharing the event-log database:
 * - the event log's retention pruner counts the whole database file + WAL
 *   against its 20 MB budget and deletes `event_log` rows oldest-first; if call
 *   history shared the file, history bytes would make the pruner delete event
 *   rows that are not actually the space problem (and vice versa the history
 *   could never be pruned by event rules);
 * - `EventLog.resetQuarantined()` destroys the database file and key material
 *   of the event log; sharing would destroy call history with it;
 * - a lost/corrupt key of one store must never make the other unreadable.
 * One mechanism (SQLCipher + Keystore wrapper + quarantine policy), separate
 * key material and files per store.
 *
 * Key-loss rule (Steve): QUARANTINE - files are set aside and writes refused;
 * never a silent wipe. Only [resetQuarantined] (an explicit user action, not
 * wired to UI yet) replaces the key material.
 *
 * The database lives in `noBackupFilesDir`: encrypted call records must never
 * ride Android auto-backup off the device (the app sets allowBackup=false too,
 * but the file location is the durable guarantee).
 *
 * Construction unwraps the key (Keystore AES-GCM, milliseconds) and the
 * database itself opens lazily on first access - call that off the main
 * thread, like any SQLite open.
 */
class CallHistoryStore(context: Context) {

    enum class State {
        /** Key material loaded; the database opens on first use. */
        OK,

        /** Key material unusable: reads empty, writes refused, files set aside. */
        QUARANTINED,

        /** Database could not be opened (disk/corruption): reads empty, writes refused. */
        UNAVAILABLE,
    }

    private val appContext = context.applicationContext

    // Lazy so a Keystore failure surfaces inside the state machine below
    // (UNAVAILABLE) instead of crashing the dialer from a property initializer.
    private val keyManager by lazy { EncryptedStoreKeyManager(appContext, keySpec(appContext)) }
    private val lock = Any()
    private var helper: SQLiteOpenHelper? = null

    @Volatile
    var state: State = State.OK
        private set

    private var passphrase: ByteArray? = null

    init {
        state = try {
            when (val load = keyManager.load()) {
                is KeyLoad.Ready -> {
                    passphrase = load.passphrase
                    State.OK
                }

                is KeyLoad.Quarantined -> {
                    keyManager.markQuarantined()
                    val moved = EncryptedStoreQuarantine.setAside(
                        databaseFile(appContext), System.currentTimeMillis(),
                    )
                    Log.w(
                        TAG,
                        "call history quarantined: ${load.reason}; set aside ${moved.size} file(s); " +
                            "writes refused until resetQuarantined()",
                    )
                    State.QUARANTINED
                }
            }
        } catch (e: Exception) {
            // Keystore failure: degrade honestly (no DB, no writes) instead of
            // crashing the dialer on startup.
            Log.w(TAG, "call history unavailable (${e.javaClass.simpleName}); reads empty, writes refused")
            State.UNAVAILABLE
        }
    }

    val isReady: Boolean get() = state == State.OK

    val writableDatabase: SQLiteDatabase
        get() = synchronized(lock) { openHelper().writableDatabase }

    val readableDatabase: SQLiteDatabase
        get() = synchronized(lock) { openHelper().readableDatabase }

    /**
     * Explicit destructive reset of a quarantined/unavailable store (a future
     * "Clear call history" action): drops the old key material and set-aside
     * files and starts a new empty database. Returns false when not needed or
     * on failure - never silently wipes.
     */
    fun resetQuarantined(): Boolean = synchronized(lock) {
        if (state == State.OK) return false
        return try {
            runCatching { helper?.close() }
            helper = null
            // An UNAVAILABLE store still has its file in place, which the new key
            // cannot open: set it aside first so reset() removes it with the rest.
            EncryptedStoreQuarantine.setAside(databaseFile(appContext), System.currentTimeMillis())
            passphrase = keyManager.reset()
            EncryptedStoreQuarantine.deleteSetAside(databaseFile(appContext))
            state = State.OK
            openHelper()
            true
        } catch (e: Exception) {
            Log.w(TAG, "call-history reset failed (${e.javaClass.simpleName})")
            state = State.UNAVAILABLE
            false
        }
    }

    fun close() {
        synchronized(lock) {
            runCatching { helper?.close() }
            helper = null
        }
    }

    private fun openHelper(): SQLiteOpenHelper {
        check(state == State.OK) { "call-history store is $state" }
        helper?.let { return it }
        SqlCipherNative.ensure()
        val created = CallHistoryOpenHelper(appContext, passphrase!!)
        try {
            // Force schema creation/verification before anything else: the old
            // plaintext store is deleted only after the encrypted one is proven
            // usable.
            created.writableDatabase
        } catch (e: Exception) {
            runCatching { created.close() }
            state = State.UNAVAILABLE
            Log.w(TAG, "call-history database failed to open (${e.javaClass.simpleName})")
            throw e
        }
        helper = created
        // No-backcompat (#851): the old plaintext file is never read. Delete it
        // (and its -wal/-shm/-journal) now that the encrypted store is open, so
        // plaintext numbers/names do not stay readable on disk.
        val deleted = LegacyCallHistoryFiles.delete(appContext.getDatabasePath(LEGACY_DB_NAME).parentFile!!)
        if (deleted.isNotEmpty()) Log.i(TAG, "removed legacy plaintext call-history files: $deleted")
        return created
    }

    private class CallHistoryOpenHelper(
        context: Context,
        passphrase: ByteArray,
    ) : SQLiteOpenHelper(
        context,
        CallHistoryStore.databaseFile(context).absolutePath,
        passphrase,
        null,
        SCHEMA_VERSION,
        MIN_SCHEMA_VERSION,
        null,
        null,
        true, // write-ahead logging: readers (UI) never block the single writer
    ) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            // FK enforcement is per connection; this is the framework call that
            // applies it to every connection in the pool (a raw PRAGMA only
            // reaches the one it runs on). Transcript deletes also run
            // explicitly, so cascade is a backstop (#834 DESIGN-C 3.3).
            db.setForeignKeyConstraintsEnabled(true)
        }

        override fun onCreate(db: SQLiteDatabase) {
            CallHistorySchema.CREATE_ALL.forEach(db::execSQL)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // SQLiteOpenHelper owns the transaction and sets user_version on
            // success. Only encrypted stores get here; the old plaintext
            // database is never read (#851 no-backcompat).
            for (version in oldVersion until newVersion) {
                val steps = CallHistorySchema.UPGRADES[version]
                    ?: error("call-history store has no upgrade path ($oldVersion -> $newVersion)")
                steps.forEach(db::execSQL)
            }
        }

        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            error("call-history store has no downgrade path ($oldVersion -> $newVersion)")
        }
    }

    companion object {
        private const val TAG = "CallHistory"

        const val LEGACY_DB_NAME = LegacyCallHistoryFiles.LEGACY_DB_NAME
        const val SCHEMA_VERSION = 2

        /** The helper drops a file older than this, so it stays at the first version. */
        private const val MIN_SCHEMA_VERSION = 1
        const val KEY_ALIAS = "evensteven_callhistory_key_v1"
        const val PREFS_NAME = "callhistory_key_store"
        const val PREF_WRAPPED_KEY = "wrapped_db_key_v1"
        const val FILE_NAME = "callhistory.db"

        fun databaseFile(context: Context): File =
            File(context.noBackupFilesDir, "callhistory/$FILE_NAME")

        private fun keySpec(context: Context) = StoreKeySpec(
            alias = KEY_ALIAS,
            prefsName = PREFS_NAME,
            wrappedKeyPref = PREF_WRAPPED_KEY,
            databaseFile = databaseFile(context),
        )
    }
}
