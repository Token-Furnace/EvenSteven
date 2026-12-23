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

    @Test
    fun anOlderEncryptedStoreIsUpgradedAndNeverDeleted() {
        // SQLiteOpenHelper deletes a database below minimumSupportedVersion.
        val source = source("src/main/java/org/evensteven/phone/data/CallHistoryStore.kt")
        assertTrue(Regex("""SCHEMA_VERSION,\s*//[^\n]*\n\s*1,\n""").containsMatchIn(source))
    }
}
