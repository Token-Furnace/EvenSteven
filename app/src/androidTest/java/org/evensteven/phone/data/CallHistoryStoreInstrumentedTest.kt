package org.evensteven.phone.data

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.evensteven.phone.eventlog.EncryptedStoreKeyManager
import org.evensteven.phone.eventlog.KeyLoad
import org.evensteven.phone.eventlog.SqlCipherNative
import org.evensteven.phone.eventlog.StoreKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented proof of the #851 encrypted-store foundation as used by call
 * history: Keystore wrap/unwrap, quarantine on a lost key, and SQLCipher
 * ciphertext at rest.
 *
 * OWED-RUN: written and compiled here, but no device/emulator was claimed for
 * this slice, so it has not been executed (host JVM cannot run Keystore or
 * SQLCipher).
 */
@RunWith(AndroidJUnit4::class)
class CallHistoryStoreInstrumentedTest {

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    private val alias = "evensteven_test_callhistory_key"
    private val prefsName = "test_callhistory_key_store"

    private lateinit var databaseFile: File

    private fun spec() = StoreKeySpec(
        alias = alias,
        prefsName = prefsName,
        wrappedKeyPref = "wrapped_db_key_v1",
        databaseFile = databaseFile,
    )

    @Before
    fun setUp() {
        databaseFile = File(context.noBackupFilesDir, "test-callhistory/test.db")
        databaseFile.parentFile?.mkdirs()
        clean()
    }

    @After
    fun tearDown() {
        clean()
    }

    private fun clean() {
        runCatching { databaseFile.delete() }
        runCatching { File(databaseFile.path + "-wal").delete() }
        runCatching { File(databaseFile.path + "-shm").delete() }
        runCatching { databaseFile.parentFile?.delete() }
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }

    @Test
    fun firstRunCreatesOneKeyAndTheNextLoadReturnsTheSameKey() {
        val manager = EncryptedStoreKeyManager(context, spec())
        val first = manager.load()
        assertTrue(first is KeyLoad.Ready)
        val second = manager.load()
        assertTrue(second is KeyLoad.Ready)
        assertArrayEquals(
            (first as KeyLoad.Ready).passphrase,
            (second as KeyLoad.Ready).passphrase,
        )
    }

    @Test
    fun unwrapFailureIsQuarantinedNeverAReset() {
        val manager = EncryptedStoreKeyManager(context, spec())
        assertTrue(manager.load() is KeyLoad.Ready)
        // Corrupt the wrapped blob: a real key loss looks like this.
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .putString("wrapped_db_key_v1", "bm90LWEtcmVhbC1rZXk=").commit()

        val load = EncryptedStoreKeyManager(context, spec()).load()
        assertTrue("corrupt key material must quarantine, got $load", load is KeyLoad.Quarantined)
    }

    @Test
    fun databaseExistsWithNoWrappedKeyIsQuarantined() {
        databaseFile.writeText("not a real db")
        val load = EncryptedStoreKeyManager(context, spec()).load()
        assertTrue(load is KeyLoad.Quarantined)
    }

    @Test
    fun explicitResetReplacesTheKey() {
        val manager = EncryptedStoreKeyManager(context, spec())
        val old = (manager.load() as KeyLoad.Ready).passphrase
        val fresh = manager.reset()
        assertFalse(old.contentEquals(fresh))
        val reloaded = (EncryptedStoreKeyManager(context, spec()).load() as KeyLoad.Ready).passphrase
        assertArrayEquals(fresh, reloaded)
    }

    @Test
    fun sqlCipherWritesCiphertextAtRestAndReadsBackWithTheSameKey() {
        SqlCipherNative.ensure()
        val passphrase = (EncryptedStoreKeyManager(context, spec()).load() as KeyLoad.Ready).passphrase

        openHelper(passphrase).use { helper ->
            helper.writableDatabase.execSQL("INSERT INTO probe (value) VALUES ('+15550100')")
        }

        // Not a plaintext SQLite file: the header is ciphertext, not
        // "SQLite format 3\0". This is the at-rest proof a reviewer can repeat
        // on any device without the key.
        val header = databaseFile.inputStream().use { stream ->
            val buffer = ByteArray(16)
            val read = stream.read(buffer)
            buffer.copyOf(read)
        }
        assertNotEquals("SQLite format 3\u0000", String(header, Charsets.ISO_8859_1))
        assertTrue("encrypted file must be non-empty", header.isNotEmpty())

        openHelper(passphrase).use { helper ->
            helper.readableDatabase.query("SELECT value FROM probe").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("+15550100", cursor.getString(0))
            }
        }
    }

    @Test
    fun wrongKeyCannotReadTheDatabase() {
        SqlCipherNative.ensure()
        val passphrase = (EncryptedStoreKeyManager(context, spec()).load() as KeyLoad.Ready).passphrase
        openHelper(passphrase).use { it.writableDatabase.execSQL("INSERT INTO probe (value) VALUES ('x')") }

        val wrong = ByteArray(32) { 7 }
        var failed = false
        try {
            openHelper(wrong).use { helper ->
                helper.readableDatabase.query("SELECT COUNT(*) FROM probe").use { it.moveToFirst() }
            }
        } catch (e: Exception) {
            failed = true
        }
        assertTrue("a wrong key must not read the store", failed)
    }

    private fun openHelper(passphrase: ByteArray): SupportSQLiteOpenHelper {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(databaseFile.absolutePath)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE probe (id INTEGER PRIMARY KEY AUTOINCREMENT, value TEXT)")
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                    error("no upgrade in this probe")
                }
            })
            .build()
        return SupportOpenHelperFactory(passphrase).create(config)
    }

    private fun assertArrayEquals(expected: ByteArray, actual: ByteArray) {
        assertTrue(
            "keys differ: ${expected.toHex()} vs ${actual.toHex()}",
            expected.contentEquals(actual),
        )
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
}
