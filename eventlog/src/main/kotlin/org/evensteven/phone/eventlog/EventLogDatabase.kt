package org.evensteven.phone.eventlog

import android.content.Context
import android.util.Log
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File

/**
 * Encrypted event-log database (v1).
 *
 * Storage decisions and their sources:
 * - **SQLCipher, whole-database encryption** (Steve, 2026-12-21: Option A,
 *   one encrypted storage foundation, no second scheme). sqlcipher-android
 *   docs: the AAR bundles the native core but the app must load it
 *   explicitly, `System.loadLibrary("sqlcipher")`.
 * - **Room + WAL**: Android's SQLite guidance (developer.android.com
 *   "Best practices for SQLite performance") is to let the framework manage
 *   journal mode; WAL is requested explicitly here because the writer is a
 *   single serial thread and pruning/readers must not block it
 *   (source.android.com "Compatibility WAL" explains the on-disk `-wal`).
 * - **Debug access**: Android Studio's Database Inspector cannot read a
 *   SQLCipher-encrypted database. Debugging goes through the app's own masked
 *   export or `run-as` + the SQLCipher shell; this is the accepted trade-off of
 *   whole-database encryption.
 * - **Kept open for the process lifetime in v1**: the audit suggested an
 *   idle-close watcher, but simplicity wins for the foundation slice - one
 *   open handle with a single writer thread; revisit when producers are wired.
 * - **auto_vacuum = INCREMENTAL**: a DELETE does not shrink a SQLite file;
 *   incremental vacuum lets the 20 MB file-size budget actually recover
 *   space after oldest-first pruning. It must be enabled before the first
 *   table exists, so [OPEN_CALLBACK] applies it once with a VACUUM when the
 *   existing mode is not INCREMENTAL (one-time cost, then a no-op).
 */
@Database(entities = [EventLogRow::class], version = 1, exportSchema = true)
abstract class EventLogDatabase : RoomDatabase() {
    abstract fun eventLogDao(): EventLogDao

    companion object {
        const val FILE_NAME = "eventlog.db"

        /**
         * The database lives under `noBackupFilesDir`, not the backed-up
         * databases dir: encrypted call records must never ride Android
         * auto-backup off the device (a restore could not decrypt them anyway,
         * but the artifact itself should not leave). Retention counts this
         * file plus its `-wal` companion.
         */
        fun databaseFile(context: Context): File =
            databaseFile(context.noBackupFilesDir)

        /**
         * The same layout for an explicit root. This overload is the single
         * source of truth for the database location: [open] and
         * [EventLogQuarantine] both resolve it here, so they can never drift
         * apart again (#865 review finding).
         */
        internal fun databaseFile(noBackupFilesDir: File): File =
            File(noBackupFilesDir, "eventlog/$FILE_NAME")

        @Volatile
        private var nativeLibraryLoaded = false

        /**
         * sqlcipher-android README: "prior to using any portion of the
         * SQLCipher for Android library, the native SQLCipher core library
         * must be loaded into the running application process ...
         * System.loadLibrary("sqlcipher")". Loading twice is harmless; the
         * flag avoids repeated JNI lookups.
         */
        private fun ensureNativeLibrary() {
            if (nativeLibraryLoaded) return
            synchronized(this) {
                if (!nativeLibraryLoaded) {
                    System.loadLibrary("sqlcipher")
                    nativeLibraryLoaded = true
                }
            }
        }

        private val OPEN_CALLBACK = object : Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                // Best effort only: a failed pragma must never turn a healthy
                // key into an apparent open failure (EventLog would quarantine).
                try {
                    val mode = db.query("PRAGMA auto_vacuum").use { cursor ->
                        if (cursor.moveToFirst()) cursor.getInt(0) else -1
                    }
                    // 0 = NONE, 1 = FULL, 2 = INCREMENTAL
                    if (mode != 2) {
                        db.execSQL("PRAGMA auto_vacuum=INCREMENTAL")
                        // The pragma only takes effect after a VACUUM; on a fresh
                        // database this is cheap, on an existing one it happens once.
                        db.execSQL("VACUUM")
                    }
                } catch (e: Exception) {
                    Log.w("EventLog", "auto_vacuum setup skipped (${e.javaClass.simpleName})")
                }
            }
        }

        /**
         * Opens (lazily) the encrypted database. [passphrase] is the random
         * SQLCipher key unwrapped from the Android Keystore; the factory takes
         * ownership of the array and clears it after keying.
         */
        fun open(context: Context, passphrase: ByteArray): EventLogDatabase {
            ensureNativeLibrary()
            val file = databaseFile(context)
            file.parentFile?.mkdirs()
            return Room.databaseBuilder(
                context.applicationContext,
                EventLogDatabase::class.java,
                file.absolutePath,
            )
                .openHelperFactory(SupportOpenHelperFactory(passphrase))
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .addCallback(OPEN_CALLBACK)
                .build()
        }
    }
}
