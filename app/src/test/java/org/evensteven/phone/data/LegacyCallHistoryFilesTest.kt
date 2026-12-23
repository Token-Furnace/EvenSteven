package org.evensteven.phone.data

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #851 no-backcompat: the old plaintext call-history files are never read, and
 * are deleted only after the encrypted store has opened. Pure JVM policy test.
 */
class LegacyCallHistoryFilesTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("legacy-callhistory").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun listsMainFileAndEverySqliteCompanion() {
        val names = listOf("evensteven.db", "evensteven.db-wal", "evensteven.db-shm", "evensteven.db-journal")
        names.forEach { File(dir, it).writeText("x") }
        assertEquals(names, LegacyCallHistoryFiles.files(dir).map { it.name })
    }

    @Test
    fun deleteRemovesEveryLegacyFileAndNothingElse() {
        val names = listOf("evensteven.db", "evensteven.db-wal", "evensteven.db-shm", "evensteven.db-journal")
        names.forEach { File(dir, it).writeText("x") }
        val other = File(dir, "eventlog.db").apply { writeText("keep") }

        assertEquals(names, LegacyCallHistoryFiles.delete(dir))

        assertTrue(LegacyCallHistoryFiles.files(dir).isEmpty())
        assertTrue("unrelated file must survive", other.exists())
    }

    @Test
    fun plainDatabasesOfEveryOldVersionAreRemoved() {
        // Released builds left version 5; early screening lab builds 6 (no
        // `cause`) or 7 (with a plain screened_calls table).
        Class.forName("org.sqlite.JDBC")
        for (version in listOf(5, 6, 7)) {
            val file = File(dir, "evensteven.db")
            java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
                connection.createStatement().use {
                    it.execute("CREATE TABLE screened_calls (reason TEXT)")
                    it.execute("PRAGMA user_version = $version")
                }
            }
            assertEquals(listOf("evensteven.db"), LegacyCallHistoryFiles.delete(dir))
            assertFalse(file.exists())
        }
    }

    @Test
    fun missingLegacyFilesAreNotAnError() {
        assertTrue(LegacyCallHistoryFiles.files(dir).isEmpty())
        assertTrue(LegacyCallHistoryFiles.delete(dir).isEmpty())
        assertFalse(File(dir, "evensteven.db").exists())
    }
}
