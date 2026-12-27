package org.evensteven.phone.eventlog.accounts

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.evensteven.phone.eventlog.ensureSqlCipherLoaded
import java.io.File

/**
 * Encrypted SIP-accounts database (#851 step 3, store C).
 *
 * **Separate database file and separate Keystore alias** from the event log:
 * accounts are low-volume transactional CRUD with no retention policy, while
 * the event log is append-only with pruning; a lost accounts key must not
 * quarantine call history (and vice versa). Both use the same mechanism
 * (SQLCipher whole-database encryption, random 32-byte key wrapped by an
 * AndroidKeyStore AES-256-GCM key), per Steve's "one encrypted storage
 * foundation" decision.
 *
 * Lives under `noBackupFilesDir`: account credentials must never ride
 * Android auto-backup off the device (a restore could not unwrap the key
 * anyway and would land in quarantine).
 */
@Database(
    entities = [
        SipAccountRow::class,
        AccountKvRow::class,
        MessageRelayRow::class,
        VoipMsTokenRow::class,
        VoipMsDidRow::class,
        QuarantinedRow::class,
    ],
    version = 2,
    exportSchema = true,
)
abstract class SipAccountsDatabase : RoomDatabase() {
    abstract fun accountsDao(): SipAccountsDao

    companion object {
        private fun SipAccountsDao.readEverything() {
            accounts()
            allKv()
            relays()
            voipMsTokens()
            voipMsDids()
            quarantined()
        }

        const val FILE_NAME = "accounts.db"

        fun databaseFile(context: Context): File =
            File(context.noBackupFilesDir, "accounts/$FILE_NAME")

        /**
         * Issue #1462: the voicemail-number column; old rows load with it empty.
         * Public only for the migration test; old rows keep every other field.
         */
        const val ADD_VOICEMAIL_NUMBER_SQL =
            "ALTER TABLE sip_accounts ADD COLUMN voicemail_number TEXT NOT NULL DEFAULT ''"

        private val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(database: androidx.sqlite.db.SupportSQLiteDatabase) {
                database.execSQL(ADD_VOICEMAIL_NUMBER_SQL)
            }
        }

        /**
         * Opens the encrypted database. [passphrase] is the random SQLCipher
         * key unwrapped from the Android Keystore; the factory takes ownership
         * of the array and clears it after keying.
         *
         * `allowMainThreadQueries`: the legacy repository API is synchronous
         * and called from `Application.onCreate` and settings click handlers.
         * This keeps behavior identical until the callers move to a
         * background dispatcher (OWED); queries here are single-row/small-set.
         */
        fun open(context: Context, passphrase: ByteArray): SipAccountsDatabase {
            ensureSqlCipherLoaded()
            val file = databaseFile(context)
            file.parentFile?.mkdirs()
            val database = Room.databaseBuilder(
                context.applicationContext,
                SipAccountsDatabase::class.java,
                file.absolutePath,
            )
                .openHelperFactory(SupportOpenHelperFactory(passphrase))
                .addMigrations(MIGRATION_1_2)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .allowMainThreadQueries()
                .build()
            // Room opens lazily; open now so a failure is seen here and the file exists (#947).
            // Opening reads only the first pages. Read every table too, or damage further in
            // would show the user an empty line list without a notice.
            try {
                val opened = database.openHelper.writableDatabase
                database.accountsDao().readEverything()
                // The reads above skip the key indexes: a damaged one would fail every save.
                opened.query("PRAGMA quick_check").use {
                    if (!it.moveToFirst() || it.getString(0) != "ok") {
                        throw SQLiteDatabaseCorruptException("quick_check failed")
                    }
                }
            } catch (e: Throwable) {
                database.close()
                throw e
            }
            return database
        }
    }
}
