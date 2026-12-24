package org.evensteven.phone.eventlog.messages

import android.content.Context
import android.util.Log
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File

/**
 * Encrypted VoIP message database (#18 store moved onto the #851 foundation).
 *
 * Same foundation as [org.evensteven.phone.eventlog.EventLogDatabase], its own
 * file and key:
 * - **SQLCipher whole-database encryption** (Steve's #851 decision: Option A,
 *   one encrypted storage foundation, no second scheme). sqlcipher-android
 *   docs: the AAR bundles the native core, the app loads it explicitly with
 *   `System.loadLibrary("sqlcipher")`.
 * - **Room + WAL**: one synchronous facade (the legacy `VoipMessageStore`
 *   contract is non-suspend), so this database deliberately keeps Room's
 *   main-thread check off at its single open site in the app adapter;
 *   WAL keeps readers from blocking the writer (source.android.com
 *   "Compatibility WAL").
 * - **`noBackupFilesDir`**, never the auto-backed-up databases dir: message
 *   bodies, addresses and names must not leave the device in a backup
 *   (`android:allowBackup` is also false). A restored wrapped key would not
 *   unwrap anyway (the Keystore key is non-exportable), so a restore lands in
 *   quarantine instead of silently wiping.
 * - **Separate file from the event log on purpose**: independent lifecycle
 *   (event-log retention must never prune messages), independent quarantine,
 *   and no forced schema migration of the already-merged event-log v1.
 */
@Database(
    entities = [VoipMessageRow::class, ConversationSeqRow::class],
    version = 4,
    exportSchema = true,
)
abstract class VoipMessagesDatabase : RoomDatabase() {
    abstract fun voipMessageDao(): VoipMessageDao

    companion object {
        const val FILE_NAME = "voip_messages.db"

        /** Under `noBackupFilesDir/messages/`; the legacy plaintext file has a different path. */
        fun databaseFile(context: Context): File = File(context.noBackupFilesDir, "messages/$FILE_NAME")

        /** Version 1 to 2. Public only for the migration test in :app. */
        const val ADD_SEND_ATTEMPT_SQL =
            "ALTER TABLE voip_messages ADD COLUMN send_attempt_started INTEGER NOT NULL DEFAULT 0"

        /** Version 1 was only in test builds, but on phones whose old plaintext store is already gone. */
        private val ADD_SEND_ATTEMPT = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) = db.execSQL(ADD_SEND_ATTEMPT_SQL)
        }

        /** Version 2 to 3. Public only for the migration test in :app. */
        const val ADD_COPY_ID_SQL = "ALTER TABLE voip_messages ADD COLUMN copy_id TEXT"

        private val ADD_COPY_ID = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) = db.execSQL(ADD_COPY_ID_SQL)
        }

        /** Version 3 to 4 (#950): the announce intent rides the message row itself. */
        const val ADD_ANNOUNCED_SQL = "ALTER TABLE voip_messages ADD COLUMN announced INTEGER NOT NULL DEFAULT 0"

        private val ADD_ANNOUNCED = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(ADD_ANNOUNCED_SQL)
                // Rows written before this flag existed were announced by the old intake; never re-notice history.
                db.execSQL("UPDATE voip_messages SET announced = 1 WHERE announced = 0")
            }
        }

        @Volatile
        private var nativeLibraryLoaded = false

        /** sqlcipher-android README: `System.loadLibrary("sqlcipher")` before any use. */
        private fun ensureNativeLibrary() {
            if (nativeLibraryLoaded) return
            synchronized(this) {
                if (!nativeLibraryLoaded) {
                    System.loadLibrary("sqlcipher")
                    nativeLibraryLoaded = true
                }
            }
        }

        /**
         * Opens the encrypted database. [passphrase] is the random SQLCipher
         * key unwrapped from the Android Keystore; the factory takes ownership
         * of the array and clears it after keying.
         */
        fun open(context: Context, passphrase: ByteArray): VoipMessagesDatabase {
            ensureNativeLibrary()
            val file = databaseFile(context)
            file.parentFile?.mkdirs()
            val database = Room.databaseBuilder(
                context.applicationContext,
                VoipMessagesDatabase::class.java,
                file.absolutePath,
            )
                .addMigrations(ADD_SEND_ATTEMPT, ADD_COPY_ID, ADD_ANNOUNCED)
                .openHelperFactory(SupportOpenHelperFactory(passphrase))
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                // The VoipMessageStore facade is synchronous by contract (the
                // legacy adapter also ran SQLite on the caller thread, incl.
                // init in Application.onCreate). Preserved deliberately; this
                // PR introduces no new threading model.
                .allowMainThreadQueries()
                .build()
            // Open now: a wrong/corrupt key or an unreadable file must fail here,
            // where the caller can quarantine, not at the first unrelated query.
            // Close the failed instance first so its file handles cannot race
            // the caller's quarantine rename.
            try {
                database.openHelper.writableDatabase
            } catch (e: Exception) {
                database.close()
                throw e
            }
            return database
        }
    }
}
