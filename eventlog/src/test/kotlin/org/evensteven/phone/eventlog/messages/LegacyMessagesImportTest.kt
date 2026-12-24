package org.evensteven.phone.eventlog.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LegacyMessagesImportTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun emptyStoreKeepsTheOldOrderNumbers() {
        assertEquals(0, LegacyMessagesImport.shift(null, 5L..9L, append = false))
        assertEquals(0, LegacyMessagesImport.shift(1L..3L, null, append = true))
    }

    @Test
    fun lateImportGoesBeforeAndRollbackImportGoesAfter() {
        val before = LegacyMessagesImport.shift(1L..3L, 5L..9L, append = false)
        assertEquals(-4L..0L, 5 + before..9 + before)
        val after = LegacyMessagesImport.shift(1L..3L, 1L..2L, append = true)
        assertEquals(4L..5L, 1 + after..2 + after)
    }

    @Test
    fun retireRemovesTheDatabaseAndItsLogs() {
        val old = files("", "-wal", "-shm", "-journal")
        assertTrue(LegacyMessagesImport.retire(old))
        assertEquals(emptyList<String>(), tmp.root.list().orEmpty().toList())
    }

    @Test
    fun interruptedRetireFinishesLater() {
        val old = files(".imported", "-wal")
        LegacyMessagesImport.removeRetired(old)
        assertEquals(emptyList<String>(), tmp.root.list().orEmpty().toList())
    }

    @Test
    fun aNewOldFileKeepsItsLogWhenTheRetiredOneGoes() {
        val old = files("", "-wal", ".imported")
        LegacyMessagesImport.removeRetired(old)
        assertTrue(old.exists())
        assertTrue(File(old.path + "-wal").exists())
        assertFalse(File(old.path + ".imported").exists())
    }

    private fun files(vararg suffixes: String): File {
        val old = File(tmp.root, "old.db")
        suffixes.forEach { File(old.path + it).writeText("x") }
        return old
    }
}
