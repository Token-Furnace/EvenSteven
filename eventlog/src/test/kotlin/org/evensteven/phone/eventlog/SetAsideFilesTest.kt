package org.evensteven.phone.eventlog

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SetAsideFilesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val database by lazy { File(folder.root, "store.db") }

    private fun write(name: String, text: String) = File(folder.root, name).writeText(text)

    private fun names() = folder.root.list().orEmpty().sorted()

    @Test
    fun restorePutsTheWholeSetBack() {
        write("store.db.quarantine-1", "main")
        write("store.db.quarantine-1-wal", "wal")

        assertTrue(SetAsideFiles.restore(database))

        assertEquals(listOf("store.db", "store.db-wal"), names())
        assertEquals("main", database.readText())
    }

    @Test
    fun aRestoreInterruptedHalfwayIsCompletedByTheNextOne() {
        // The process died after the -wal was put back; the next start set it aside again, later.
        write("store.db.quarantine-1", "main")
        write("store.db.quarantine-2-wal", "wal")

        assertTrue(SetAsideFiles.restore(database))

        assertEquals("wal", File(folder.root, "store.db-wal").readText())
        assertEquals("main", database.readText())
    }

    @Test
    fun nothingSetAsideRestoresNothing() {
        write("store.db.quarantine-1-wal", "wal")

        assertFalse(SetAsideFiles.restore(database))
        assertEquals(listOf("store.db.quarantine-1-wal"), names())
    }

    @Test
    fun keptFilesAreNeverRestored() {
        write("store.db.quarantine-1", "main")
        SetAsideFiles.keep(database, 7)

        assertFalse(SetAsideFiles.restore(database))
        assertEquals(listOf("kept-7-store.db.quarantine-1"), names())
    }

    @Test
    fun aLeftOverWalStopsAFreshStart() {
        write("store.db-wal", "wal")

        assertThrows(IllegalStateException::class.java) { SetAsideFiles.keep(database, 7) }
        assertEquals(listOf("store.db-wal"), names())
    }
}
