package org.evensteven.phone.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Code-level plaintext guard for #851 step 3 (store A): the call-history store
 * must be the SQLCipher-backed [CallHistoryStore], and the old plaintext
 * database name must appear only in [LegacyCallHistoryFiles]; the import reads it
 * once and it is deleted.
 *
 * Host JVM cannot open SQLCipher, so this is the reviewable static half; the
 * at-rest ciphertext proof is CallHistoryStoreInstrumentedTest (OWED-run).
 */
class CallHistoryEncryptionPinsTest {

    private fun source(path: String): String = File(path).readText()

    @Test
    fun repositoryUsesTheEncryptedStoreAndNoAndroidSqliteOpenHelper() {
        val source = source("src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt")
        assertTrue(source.contains("private val store by lazy { CallHistoryStore(appContext) }"))
        assertFalse(
            "android.database.sqlite (plaintext) must be gone from the store",
            source.contains("android.database.sqlite"),
        )
        assertFalse(
            "no plaintext database opener may survive",
            source.contains("openOrCreateDatabase"),
        )
    }

    @Test
    fun oldPlaintextDatabaseNameAppearsOnlyInOnePlace() {
        val hits = File("src/main/java")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("\"evensteven.db\"") }
            .map { it.name }
            .sorted()
            .toList()
        assertEquals(listOf("LegacyCallHistoryFiles.kt"), hits)
    }

    @Test
    fun theOldFileIsDeletedInOnePlaceAndOnlyByTheTestedMove() {
        // The order of its steps is proven in LegacyCallHistoryMoveTest.
        val hits = File("src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.readText().contains("LegacyCallHistoryFiles.delete(") }
            .map { it.name }.toList()
        assertEquals(listOf("LegacyCallHistoryMove.kt"), hits)
        val store = source("src/main/java/org/evensteven/phone/data/CallHistoryStore.kt")
        assertTrue(store.contains("wal_checkpoint(TRUNCATE)"))
        assertTrue(store.contains("check(busy == 0)"))
        assertTrue(store.contains("Os.fsync("))
    }

    @Test
    fun aDamagedOldDatabaseIsNotDeletedByAndroid() {
        // Without an own handler, Android's DefaultDatabaseErrorHandler deletes the file.
        val source = source("src/main/java/org/evensteven/phone/data/CallHistoryStore.kt")
        assertTrue(source.contains("DatabaseErrorHandler { Log.w("))
    }

    @Test
    fun anOlderEncryptedStoreIsUpgradedAndNeverDeleted() {
        // SQLiteOpenHelper deletes a database below minimumSupportedVersion.
        val source = source("src/main/java/org/evensteven/phone/data/CallHistoryStore.kt")
        assertTrue(Regex("""SCHEMA_VERSION,\s*//[^\n]*\n\s*1,\n""").containsMatchIn(source))
    }
}
