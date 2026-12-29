package org.evensteven.phone.data

import android.content.Context
import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.system.Os
import android.system.OsConstants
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

    /**
     #1521: the technical reason the last load/open produced, shown through
     Recents "See more info" only when the history read failed. Fixed keystore
     reasons carry no names, numbers or call details; the read/open failure
     messages are captured the same way and filtered before they are exposed.
     */
    @Volatile
    private var lastLoadReason: String? = null

    /** The technical reason for the current QUARANTINED/UNAVAILABLE state, if known. */
    val loadReason: String? get() = lastLoadReason

    @Volatile
    private var importFailed = false

    private val legacyDir: File get() = appContext.getDatabasePath(LEGACY_DB_NAME).parentFile!!

    /**
     * True when the old plaintext history is still waiting because it could not
     * be imported (or this store cannot be used). The user must be told.
     */
    val legacyHistoryStranded: Boolean
        get() = importFailed || (state != State.OK && LegacyCallHistoryFiles.main(legacyDir).exists())

    init {
        state = try {
            when (val load = keyManager.load()) {
                is KeyLoad.Ready -> {
                    passphrase = load.passphrase
                    State.OK
                }

                is KeyLoad.Quarantined -> {
                    keyManager.markQuarantined()
                    lastLoadReason = load.reason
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
            lastLoadReason = e.message ?: e.javaClass.simpleName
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
            lastLoadReason = null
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
            lastLoadReason = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "call-history database failed to open (${e.javaClass.simpleName})")
            throw e
        }
        helper = created
        // Before any other read or write: the import may renumber stored calls,
        // which is only safe while nobody holds their ids.
        importLegacyHistory(created.writableDatabase)
        return created
    }

    /** Moves the old plaintext history into this store; see [LegacyCallHistoryMove]. */
    private fun importLegacyHistory(db: SQLiteDatabase) {
        // Files still there after the move means the cleanup (sync/delete) did
        // not finish: the copy is safe, but the plaintext residue must be
        // retried AND told, not silently left (a later start deletes it).
        importFailed = !legacyMove(db).run() || LegacyCallHistoryFiles.files(legacyDir).isNotEmpty()
    }

    /**
     * The user cleared the call history: calls in an old file that is still
     * waiting must not come back. Call inside the clearing transaction.
     */
    fun onCallHistoryCleared(db: SQLiteDatabase) = legacyMove(db).onCallHistoryCleared()

    private fun legacyMove(db: SQLiteDatabase) = LegacyCallHistoryMove(
        legacyDir,
        sql(db::execSQL) { db.rawQuery(it, null) },
        object : LegacyCallHistoryMove.Platform {
            override fun transaction(block: () -> Unit) {
                db.beginTransaction()
                try {
                    block()
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }

            override fun readOld(file: File, block: (ImportSql) -> Unit) =
                openLegacy(file).use { old -> block(sql(old::execSQL) { old.rawQuery(it, null) }) }

            override fun syncStore() {
                // The checkpoint syncs the write-ahead log and the database file.
                val busy = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst(); it.getInt(0) }
                check(busy == 0) { "checkpoint busy" }
            }

            override fun syncDirectory(directory: File) {
                val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
                try {
                    Os.fsync(fd)
                } finally {
                    Os.close(fd)
                }
            }

            override fun log(message: String) {
                Log.w(TAG, message)
            }
        },
    )

    /**
     * Read-write, so SQLite can recover calls still in a -wal or -journal file.
     * The error handler matters: Android's default one DELETES a damaged database.
     */
    private fun openLegacy(file: File): android.database.sqlite.SQLiteDatabase =
        android.database.sqlite.SQLiteDatabase.openDatabase(
            file.path,
            null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE or
                android.database.sqlite.SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            DatabaseErrorHandler { Log.w(TAG, "old call-history database is damaged; kept") },
        )

    private fun sql(execute: (String, Array<Any?>) -> Unit, query: (String) -> Cursor) = object : ImportSql {
        override fun exec(sql: String, vararg args: Any?) = execute(sql, arrayOf(*args))

        override fun forEachRow(sql: String, block: (List<Any?>) -> Unit) = query(sql).use { cursor ->
            while (cursor.moveToNext()) {
                block(
                    List(cursor.columnCount) { i ->
                        when (cursor.getType(i)) {
                            Cursor.FIELD_TYPE_NULL -> null
                            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                            Cursor.FIELD_TYPE_STRING -> cursor.getString(i)
                            else -> throw LegacyImportException("unexpected value type")
                        }
                    },
                )
            }
        }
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
        // minimumSupportedVersion: SQLCipher DELETES an older database. Never raise it.
        1,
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

        override fun onOpen(db: SQLiteDatabase) {
            super.onOpen(db)
            db.execSQL(CallHistorySchema.NEAR_WRITE_UP)
            db.execSQL(CallHistorySchema.CALL_QUALITY)
            // Telemetry 2 (#851): a pre-existing v2 database (same version, so no
            // upgrade step runs) gets the trace tables here, exactly like
            // NEAR_WRITE_UP above; CREATE TABLE IF NOT EXISTS is a no-op for a
            // store that already has them.
            db.execSQL(CallHistorySchema.SIP_CALL_TRACE)
            db.execSQL(CallHistorySchema.CALL_END_REASON)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // The helper runs this in one transaction.
            CallHistorySchema.upgrade(oldVersion, newVersion, db::execSQL)
        }

        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            error("call-history store has no downgrade path ($oldVersion -> $newVersion)")
        }
    }

    companion object {
        private const val TAG = "CallHistory"

        const val LEGACY_DB_NAME = LegacyCallHistoryFiles.LEGACY_DB_NAME
        const val SCHEMA_VERSION = CallHistorySchema.VERSION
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
