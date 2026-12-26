package org.evensteven.phone.data

import java.io.File
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Interrupts [LegacyCallHistoryMove] at every step, against real SQLite and real files. */
class LegacyCallHistoryMoveTest {

    /** Cuts a run off at a step: nothing after that step happens. */
    private class Killed : Error()

    private lateinit var dir: File
    private lateinit var store: Connection
    private val old get() = LegacyCallHistoryFiles.main(dir)
    private val steps = mutableListOf<String>()

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        dir = Files.createTempDirectory("legacy-move").toFile()
        store = DriverManager.getConnection("jdbc:sqlite:${File(dir, "new.db")}")
        CallHistorySchema.CREATE_ALL.forEach { store.run(it) }
        DriverManager.getConnection("jdbc:sqlite:$old").use { db ->
            listOf(CallHistorySchema.SIP_CALL_LOGS, CallHistorySchema.FAVORITES).forEach { db.run(it) }
            db.run(
                "INSERT INTO sip_call_logs (remote_number, remote_name, account_id, account_label, direction, timestamp_ms," +
                    " duration_sec) VALUES ('1', 'old one', 'a', 'a', 'MISSED', 1, 0), ('2', 'old two', 'a', 'a', 'MISSED', 2, 0)",
            )
            db.run("INSERT INTO favorites (name, number, pinned_line_key) VALUES ('fav', '3', '')")
        }
    }

    @After
    fun tearDown() {
        store.close()
        dir.deleteRecursively()
    }

    private fun Connection.run(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun sql(db: Connection) = object : ImportSql {
        override fun exec(sql: String, vararg args: Any?) {
            db.prepareStatement(sql).use { stmt ->
                args.forEachIndexed { i, value -> stmt.setObject(i + 1, value) }
                stmt.execute()
            }
        }

        override fun forEachRow(sql: String, block: (List<Any?>) -> Unit) {
            db.createStatement().use { stmt ->
                stmt.executeQuery(sql).use { rs ->
                    while (rs.next()) {
                        block(List(rs.metaData.columnCount) { i -> rs.getObject(i + 1).let { if (it is Int) it.toLong() else it } })
                    }
                }
            }
        }
    }

    /** [action] runs just before the step named [at]. */
    private fun move(at: String? = null, action: () -> Unit = { throw Killed() }) = LegacyCallHistoryMove(
        dir,
        sql(store),
        object : LegacyCallHistoryMove.Platform {
            private fun step(name: String) {
                steps += name + if (old.exists()) " (old file present)" else ""
                if (at == name) action()
            }

            override fun transaction(block: () -> Unit) {
                store.autoCommit = false
                try {
                    block()
                    step("commit")
                    store.commit()
                } catch (e: Throwable) {
                    store.rollback()
                    throw e
                } finally {
                    store.autoCommit = true
                }
            }

            override fun readOld(file: File, block: (ImportSql) -> Unit) {
                step("read")
                DriverManager.getConnection("jdbc:sqlite:$file").use { block(sql(it)) }
            }

            override fun syncStore() = step("sync store")
            override fun syncDirectory(directory: File) = step("sync directory")
            override fun log(message: String) = Unit
        },
    )

    private fun column(query: String): List<Any?> = buildList { sql(store).forEachRow(query) { add(it[0]) } }
    private fun names() = column("SELECT remote_name FROM sip_call_logs ORDER BY id")
    private fun flags() = column("SELECT flag FROM legacy_import_state")

    private fun assertMovedOnce() {
        assertEquals(listOf<Any?>("old one", "old two"), names())
        assertEquals(emptyList<File>(), LegacyCallHistoryFiles.files(dir))
        assertEquals(emptyList<Any?>(), flags())
    }

    @Test
    fun theOldFileGoesOnlyAfterTheCopyIsCommittedAndSynced() {
        assertTrue(move().run())
        assertEquals(
            listOf("read (old file present)", "commit (old file present)", "sync store (old file present)", "sync directory"),
            steps,
        )
        assertMovedOnce()
        steps.clear()
        assertTrue(move().run()) // nothing left to do
        assertEquals(emptyList<String>(), steps)
        assertMovedOnce()
    }

    @Test
    fun aRunCutOffAtAnyStepIsCompletedByTheNextOneWithoutDuplicates() {
        for (step in listOf("read", "commit")) {
            assertFalse(step, move(step).run())
            assertTrue(old.exists())
            assertEquals(emptyList<Any?>(), names())
        }
        for (step in listOf("sync store", "sync directory")) {
            assertTrue(step, move(step).run())
            assertEquals(listOf<Any?>("old one", "old two"), names())
            assertEquals(listOf<Any?>("imported"), flags())
        }
        assertTrue(move().run())
        assertMovedOnce()
    }

    @Test
    fun anImportedFileThatIsStillThereIsDeletedAndNotImportedAgain() {
        move("sync store").run()
        assertTrue(old.exists())
        steps.clear()
        assertTrue(move().run())
        assertFalse("read again", steps.any { it.startsWith("read") })
        assertMovedOnce()
    }

    @Test
    fun aFileThatPowerLossBringsBackIsNotImportedAgain() {
        val copy = old.readBytes()
        move("sync directory") {
            old.writeBytes(copy)
            throw Killed()
        }.run()
        assertTrue(move().run())
        assertMovedOnce()
    }

    @Test
    fun runningOutOfMemoryIsReportedAndKeepsTheOldFile() {
        assertFalse(move("commit") { throw OutOfMemoryError() }.run())
        assertTrue(old.exists())
        assertTrue(move().run())
        assertMovedOnce()
    }

    @Test
    fun aDamagedOldFileIsReportedAndKeptUnchanged() {
        val damaged = ByteArray(8192) { 0x55 }
        old.writeBytes(damaged)
        assertFalse(move().run())
        assertTrue(damaged.contentEquals(old.readBytes()))
        assertEquals(emptyList<Any?>(), flags())
    }

    @Test
    fun callsClearedWhileTheOldFileWaitsDoNotComeBackButFavoritesDo() {
        move("read").run()
        move().onCallHistoryCleared()
        assertTrue(move().run())
        assertEquals(emptyList<Any?>(), names())
        assertEquals(listOf<Any?>("fav"), column("SELECT name FROM favorites"))
        assertEquals(emptyList<File>(), LegacyCallHistoryFiles.files(dir))
        assertEquals(emptyList<Any?>(), flags())
    }

    @Test
    fun companionsWithoutTheMainFileAreRemoved() {
        old.delete()
        listOf("-wal", "-shm", "-journal").forEach { File(dir, old.name + it).writeText("x") }
        assertTrue(move().run())
        assertEquals(emptyList<File>(), LegacyCallHistoryFiles.files(dir))
        assertEquals(emptyList<Any?>(), names())
    }

    @Test
    fun anUnreadableOldFileIsKeptAndReported() {
        assertFalse(move("read") { throw SecurityException("denied") }.run())
        assertTrue(old.exists())
        assertEquals(emptyList<Any?>(), flags())
        assertEquals(emptyList<Any?>(), names())
        // The next start can still import it.
        assertTrue(move().run())
        assertMovedOnce()
    }

    @Test
    fun theStoreStillTakesNewCallsAfterAFailedMove() {
        old.writeBytes(ByteArray(8192) { 0x55 })
        assertFalse(move().run())
        store.run(
            "INSERT INTO sip_call_logs (remote_number, remote_name, account_id, account_label," +
                " direction, timestamp_ms, duration_sec) VALUES ('new', 'new', 'a', 'a', 'MISSED', 3, 0)",
        )
        assertEquals(listOf<Any?>("new"), names())
    }
}
