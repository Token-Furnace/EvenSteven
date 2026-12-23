package org.evensteven.phone.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Code-level plaintext guard for #851 step 3 (store A): the call-history store
 * must be the SQLCipher-backed [CallHistoryStore], and the old plaintext
 * database name must appear only in [LegacyCallHistoryFiles] (deletion), never
 * as an open path.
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
    fun oldPlaintextDatabaseNameAppearsOnlyInTheLegacyCleanup() {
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
    fun upgradingNeverDeletesAnEncryptedStore() {
        // The sixth constructor argument is SQLCipher's minimumSupportedVersion:
        // a database older than it is deleted, so it must stay at the first one.
        val source = source("src/main/java/org/evensteven/phone/data/CallHistoryStore.kt")
        val arguments = source.substringAfter("SCHEMA_VERSION,\n").substringBefore("null,")
        assertEquals("1,", arguments.lines().map(String::trim).single { it.isNotEmpty() && !it.startsWith("//") })
        assertTrue(source.contains("CallHistorySchema.upgrade(oldVersion, newVersion, db::execSQL)"))
        assertEquals(2, CallHistorySchema.VERSION)
    }

    @Test
    fun blockReasonsAreWrittenOnlyToTheEncryptedStore() {
        val writers = File("src/main/java")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.readText().contains("screened_calls") }
            .map { it.name }
            .sorted()
            .toList()
        assertEquals(listOf("CallHistorySchema.kt", "UnifiedCallLogRepository.kt"), writers)
    }

    @Test
    fun legacyFileSweepRunsOnlyAfterTheEncryptedStoreOpened() {
        // Data safety: the plaintext file is the only copy of the old history
        // on the first launch of this version; deleting it before a successful
        // encrypted open would destroy it on a failed open.
        val source = source("src/main/java/org/evensteven/phone/data/CallHistoryStore.kt")
        val openedAt = source.indexOf("created.writableDatabase")
        val sweptAt = source.indexOf("LegacyCallHistoryFiles.delete")
        assertTrue("the encrypted open must be forced in openHelper", openedAt >= 0)
        assertTrue("the legacy sweep must exist", sweptAt >= 0)
        assertTrue("legacy sweep must run AFTER the encrypted open", openedAt < sweptAt)
    }
}
