package org.evensteven.phone.eventlog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #865 follow-up: pins the two quarantine rules that the foundation slice got
 * wrong.
 *
 * 1. Path: the quarantine must operate on the SAME file the database is opened
 *    from ([EventLogDatabase.databaseFile]), not on `Context.getDatabasePath`
 *    (a different directory) - otherwise it silently moves nothing.
 * 2. Sticky: a recorded quarantine must survive a restart and win over a key
 *    that would otherwise look READY, until an explicit reset.
 *
 * Host-JVM only (plain [File]s in a temp dir): the keystore/prefs half is
 * Android and stays covered by the instrumentation the PR body owes.
 */
class EventLogQuarantineTest {

    private fun root(): File =
        kotlin.io.path.createTempDirectory("eventlog-quarantine").toFile()
            .also { it.deleteOnExit() }

    // ---- path resolution pin ---------------------------------------------

    @Test
    fun databaseFileIsUnderTheNoBackupEventlogDirectory() {
        val noBackup = root()
        assertEquals(
            File(noBackup, "eventlog/eventlog.db"),
            EventLogDatabase.databaseFile(noBackup),
        )
    }

    // ---- set aside the real file, not another directory ------------------

    @Test
    fun setAsideMovesTheDatabaseAndItsCompanions() {
        val noBackup = root()
        val database = EventLogDatabase.databaseFile(noBackup)
        database.parentFile!!.mkdirs()
        val wal = File(database.path + "-wal")
        val shm = File(database.path + "-shm")
        database.writeText("db")
        wal.writeText("wal")
        shm.writeText("shm")

        val moved = EventLogQuarantine.setAside(database, nowWallMs = 0L)

        assertEquals(3, moved.size)
        assertFalse("live database must be gone", database.exists())
        assertFalse(wal.exists())
        assertFalse(shm.exists())
        assertTrue(moved.all { it.name.startsWith("eventlog.db.quarantine-") })
        assertTrue(moved.all { it.parentFile == database.parentFile })
        assertEquals("db", moved.single { it.name.endsWith("19700101T000000Z") }.readText())
    }

    @Test
    fun setAsideDoesNothingWhenTheDatabaseIsNotThere() {
        val noBackup = root()
        // The old bug: a database in databases/ was never seen from here.
        File(noBackup, "databases/eventlog.db").apply { parentFile!!.mkdirs(); writeText("wrong place") }

        assertEquals(emptyList<File>(), EventLogQuarantine.setAside(EventLogDatabase.databaseFile(noBackup), 0L))
    }

    // ---- explicit reset is the only deletion ----------------------------

    @Test
    fun deleteSetAsideRemovesOnlyQuarantinedCopies() {
        val noBackup = root()
        val database = EventLogDatabase.databaseFile(noBackup)
        database.parentFile!!.mkdirs()
        database.writeText("live")
        val quarantined = File(database.parentFile, "eventlog.db.quarantine-20260101T000000Z")
        val quarantinedWal = File(database.parentFile, "eventlog.db.quarantine-20260101T000000Z-wal")
        quarantined.writeText("old")
        quarantinedWal.writeText("old")
        File(database.parentFile, "unrelated.db").writeText("keep")

        assertTrue(EventLogQuarantine.hasSetAside(database))
        EventLogQuarantine.deleteSetAside(database)

        assertFalse(quarantined.exists())
        assertFalse(quarantinedWal.exists())
        assertFalse("set-aside copies are gone", EventLogQuarantine.hasSetAside(database))
        assertTrue("the live database is never deleted here", database.exists())
        assertTrue(File(database.parentFile, "unrelated.db").exists())
    }

    @Test
    fun hasSetAsideIsFalseOnACleanStore() {
        assertFalse(EventLogQuarantine.hasSetAside(EventLogDatabase.databaseFile(root())))
    }

    // ---- sticky quarantine decision -------------------------------------

    @Test
    fun aRecordedQuarantineWinsOverAKeyThatWouldLookReady() {
        // The marker is a fourth input: without it a still-unwrappable key looks
        // READY on the next launch and opens a fresh empty database.
        assertEquals(
            EventLogKeyState.QUARANTINED,
            KeyDecision.decide(
                blobExists = true,
                unwrapSucceeded = true,
                databaseExists = false,
                quarantineMarked = true,
            ),
        )
        // Without the marker the same inputs are a normal ready open.
        assertEquals(
            EventLogKeyState.READY,
            KeyDecision.decide(true, true, false, quarantineMarked = false),
        )
    }

    @Test
    fun aRecordedQuarantineAlsoBlocksFirstRun() {
        assertEquals(
            EventLogKeyState.QUARANTINED,
            KeyDecision.decide(false, false, false, quarantineMarked = true),
        )
    }
}
