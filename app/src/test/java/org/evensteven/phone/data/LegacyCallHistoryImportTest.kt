package org.evensteven.phone.data

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Real-SQLite proof of [LegacyCallHistoryImport] for every version of the old
 * plaintext `evensteven.db`. The old DDL here is frozen: those builds shipped.
 */
class LegacyCallHistoryImportTest {

    private lateinit var dir: Path
    private lateinit var legacy: Connection
    private lateinit var store: Connection

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        dir = Files.createTempDirectory("legacy-import")
        legacy = open("old.db")
        store = open("new.db")
        store.run("PRAGMA foreign_keys = ON")
        CallHistorySchema.CREATE_ALL.forEach { store.run(it) }
    }

    @After
    fun tearDown() {
        legacy.close()
        store.close()
        dir.toFile().deleteRecursively()
    }

    private fun open(name: String) = DriverManager.getConnection("jdbc:sqlite:${dir.resolve(name)}")

    private fun Connection.run(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.rows(sql: String): List<List<Any?>> = buildList { sql(this@rows).forEachRow(sql) { add(it) } }

    private fun sql(connection: Connection, failAtWrite: Int = -1, failWhen: (String) -> Boolean = { false }) = object : ImportSql {
        private var writes = 0

        override fun exec(sql: String, vararg args: Any?) {
            if (++writes == failAtWrite || failWhen(sql)) error("simulated crash")
            connection.prepareStatement(sql).use { stmt ->
                args.forEachIndexed { i, value -> stmt.setObject(i + 1, value) }
                stmt.execute()
            }
        }

        override fun forEachRow(sql: String, block: (List<Any?>) -> Unit) {
            connection.createStatement().use { stmt ->
                stmt.executeQuery(sql).use { rs ->
                    while (rs.next()) {
                        block(List(rs.metaData.columnCount) { i -> rs.getObject(i + 1).let { if (it is Int) it.toLong() else it } })
                    }
                }
            }
        }
    }

    /** One transaction, as [CallHistoryStore] does it. */
    private fun import(failAtWrite: Int = -1, skipCalls: Boolean = false, failWhen: (String) -> Boolean = { false }): Map<String, Long> {
        store.autoCommit = false
        try {
            val counts = LegacyCallHistoryImport.run(sql(legacy), sql(store, failAtWrite, failWhen), skipCalls)
            store.commit()
            return counts
        } catch (e: Exception) {
            store.rollback()
            throw e
        } finally {
            store.autoCommit = true
        }
    }

    /** The old schema as [version] created or upgraded it, with two calls and two favorites. */
    private fun seed(version: Int) {
        legacy.run("CREATE TABLE android_metadata (locale TEXT)")
        legacy.run(
            "CREATE TABLE sip_call_logs (id INTEGER PRIMARY KEY AUTOINCREMENT, remote_number TEXT NOT NULL," +
                " remote_name TEXT NOT NULL, account_id TEXT NOT NULL, account_label TEXT NOT NULL," +
                " direction TEXT NOT NULL, timestamp_ms INTEGER NOT NULL, duration_sec INTEGER NOT NULL)",
        )
        legacy.run(
            "CREATE TABLE favorites (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL," +
                " number TEXT NOT NULL, pinned_line_key TEXT NOT NULL)",
        )
        // Id 1 was deleted by the user, id 9 too: neither may be given out again.
        legacy.run(
            "INSERT INTO sip_call_logs (id, remote_number, remote_name, account_id, account_label, direction," +
                " timestamp_ms, duration_sec) VALUES (2, '+15550100', 'Zoë', 'a', 'Home', 'INCOMING', 2000, 42)," +
                " (5, 'sip:bob@example.org', '', 'b', '', 'MISSED', 1000, 0), (9, 'x', 'x', 'x', 'x', 'MISSED', 1, 0)",
        )
        legacy.run("DELETE FROM sip_call_logs WHERE id = 9")
        legacy.run("INSERT INTO favorites VALUES (3, 'Zoë', '+1 555 0100', 'sip:a'), (4, 'Bob', 'sip:bob@example.org', '')")
        if (version >= 2) {
            legacy.run("CREATE TABLE caller_labels (number_key TEXT PRIMARY KEY NOT NULL, label TEXT NOT NULL, updated_ms INTEGER NOT NULL)")
            legacy.run("INSERT INTO caller_labels VALUES ('15550100', 'Neighbour', 7)")
        }
        if (version >= 3) {
            legacy.run("ALTER TABLE sip_call_logs ADD COLUMN name_source TEXT NOT NULL DEFAULT 'UNKNOWN'")
            legacy.run("UPDATE sip_call_logs SET name_source = 'CONTACT' WHERE id = 2")
        }
        if (version >= 4) {
            legacy.run(
                "CREATE TABLE merged_call_seq (source TEXT NOT NULL, source_id INTEGER NOT NULL," +
                    " seq INTEGER PRIMARY KEY AUTOINCREMENT, UNIQUE(source, source_id))",
            )
            legacy.run("INSERT INTO merged_call_seq VALUES ('$SIP', 2, 1), ('$SYSTEM', 77, 2), ('$SIP', 5, 3)")
        }
        if (version >= 5) {
            legacy.run(CallHistorySchema.TRANSCRIPT_META)
            legacy.run(CallHistorySchema.TRANSCRIPT_SEGMENTS)
            legacy.run("INSERT INTO sip_call_transcript_meta (call_id, actual, segment_count) VALUES (2, 'on-device', 2)")
            legacy.run("INSERT INTO sip_call_transcript_segments VALUES (2, 1, 'NEAR', 'FINAL', 'hello', 0, 10), (2, 2, 'FAR', 'GAP', '', 10, 20)")
        }
        if (version >= 6) addCause()
        if (version >= 7) addScreened()
        legacy.run("PRAGMA user_version = $version")
    }

    private fun addCause() {
        legacy.run("ALTER TABLE sip_call_logs ADD COLUMN cause TEXT")
        legacy.run("UPDATE sip_call_logs SET cause = '{\"sip\":486}' WHERE id = 5")
    }

    private fun addScreened() {
        legacy.run("CREATE TABLE screened_calls (id INTEGER PRIMARY KEY AUTOINCREMENT, transport TEXT NOT NULL, timestamp_ms INTEGER NOT NULL, reason TEXT NOT NULL)")
        legacy.run("INSERT INTO screened_calls VALUES (6, 'SIP', 1000, 'FOREIGN')")
    }

    private fun assertBaseImported(version: Int, hasCause: Boolean = version >= 6) {
        assertEquals(
            listOf(
                listOf(2L, "+15550100", "Zoë", "a", "Home", "INCOMING", 2000L, 42L, if (version >= 3) "CONTACT" else "UNKNOWN", null),
                listOf(5L, "sip:bob@example.org", "", "b", "", "MISSED", 1000L, 0L, "UNKNOWN", if (hasCause) "{\"sip\":486}" else null),
            ),
            store.rows("SELECT id, remote_number, remote_name, account_id, account_label, direction, timestamp_ms, duration_sec, name_source, cause FROM sip_call_logs ORDER BY id"),
        )
        assertEquals(
            listOf(listOf(3L, "Zoë", "+1 555 0100", "sip:a"), listOf(4L, "Bob", "sip:bob@example.org", "")),
            store.rows("SELECT * FROM favorites ORDER BY id"),
        )
        if (version >= 2) assertEquals(listOf(listOf("15550100", "Neighbour", 7L)), store.rows("SELECT * FROM caller_labels"))
        if (version >= 4) {
            assertEquals(
                listOf(listOf(SIP, 2L, 1L), listOf(SYSTEM, 77L, 2L), listOf(SIP, 5L, 3L)),
                store.rows("SELECT * FROM merged_call_seq ORDER BY seq"),
            )
        }
        if (version >= 5) {
            assertEquals(legacy.rows("SELECT * FROM sip_call_transcript_meta"), store.rows("SELECT * FROM sip_call_transcript_meta"))
            assertEquals(legacy.rows("SELECT * FROM sip_call_transcript_segments"), store.rows("SELECT * FROM sip_call_transcript_segments"))
        }
    }

    @Test
    fun everyOldVersionIsImportedCompletely() {
        for (version in 1..7) {
            tearDown()
            setUp()
            seed(version)
            val counts = import()
            assertBaseImported(version)
            assertEquals("v$version", 2L, counts["sip_call_logs"])
            if (version >= 7) assertEquals(listOf(listOf(6L, "SIP", 1000L, "FOREIGN")), store.rows("SELECT * FROM screened_calls"))
            store.run("INSERT INTO sip_call_logs (remote_number, remote_name, account_id, account_label, direction, timestamp_ms, duration_sec) VALUES ('n','','','','MISSED',1,0)")
            assertEquals("v$version: a deleted id is never reused", listOf(listOf(10L)), store.rows("SELECT MAX(id) FROM sip_call_logs"))
        }
    }

    @Test
    fun labDatabasesThatReusedAVersionNumberAreImported() {
        // v5 with cause and call_failures (#833 builds; this is what the test phones hold).
        seed(5)
        addCause()
        legacy.run(CallHistorySchema.CALL_FAILURES)
        legacy.run("INSERT INTO call_failures (ended_at_ms, chain_json) VALUES (9, '[]')")
        import()
        assertBaseImported(5, hasCause = true)
        assertEquals(listOf(listOf(1L, 9L, "[]", "CELLULAR")), store.rows("SELECT * FROM call_failures"))

        // v6 with screened_calls but without cause (early #957 builds).
        tearDown()
        setUp()
        seed(5)
        addScreened()
        legacy.run("PRAGMA user_version = 6")
        import()
        assertBaseImported(5)
        assertEquals(listOf(listOf(6L, "SIP", 1000L, "FOREIGN")), store.rows("SELECT * FROM screened_calls"))
    }

    @Test
    fun aCrashAtAnyWriteLeavesTheStoreUntouchedAndTheNextRunIsComplete() {
        seed(7)
        var write = 1
        while (runCatching { import(failAtWrite = write) }.isFailure) {
            for (table in TABLES) assertEquals("$table after crash at write $write", emptyList<Any>(), store.rows("SELECT * FROM $table"))
            write++
        }
        assertTrue("the crash points must cover every copied row", write > 15)
        assertBaseImported(7)
    }

    @Test
    fun callsRecordedAfterAFailedImportStayNewerThanTheOldOnes() {
        seed(5)
        store.run("INSERT INTO sip_call_logs (id, remote_number, remote_name, account_id, account_label, direction, timestamp_ms, duration_sec) VALUES (1,'new1','','','','MISSED',1,0), (2,'new2','','','','MISSED',1,0)")
        store.run("INSERT INTO sip_call_transcript_meta (call_id, actual) VALUES (2, 'new')")
        store.run("INSERT INTO sip_call_transcript_segments VALUES (2, 1, 'NEAR', 'FINAL', 'new', 0, 1)")
        store.run("INSERT INTO merged_call_seq VALUES ('$SYSTEM', 77, 1), ('$SIP', 1, 2), ('$SYSTEM', 78, 3), ('$SIP', 2, 4)")
        store.run("INSERT INTO favorites VALUES (3, 'Zoë new', '15550100', '')")
        store.run("INSERT INTO caller_labels VALUES ('15550100', 'New label', 9)")

        import()

        assertEquals(
            listOf("+15550100", "sip:bob@example.org", "new1", "new2"),
            store.rows("SELECT remote_number FROM sip_call_logs ORDER BY id").map { it[0] },
        )
        assertEquals(
            "each transcript stays with its call",
            listOf(listOf("+15550100", "on-device", 2L), listOf("new2", "new", 1L)),
            store.rows(
                "SELECT remote_number, actual, (SELECT COUNT(*) FROM sip_call_transcript_segments s WHERE s.call_id = c.id)" +
                    " FROM sip_call_logs c JOIN sip_call_transcript_meta m ON m.call_id = c.id ORDER BY c.id",
            ),
        )
        assertEquals(
            "old order first, then the new calls; a system call known to both keeps its old place",
            listOf("+15550100", "77", "sip:bob@example.org", "new1", "78", "new2"),
            store.rows(
                "SELECT COALESCE(c.remote_number, source_id || '') FROM merged_call_seq q" +
                    " LEFT JOIN sip_call_logs c ON q.source = '$SIP' AND c.id = q.source_id ORDER BY seq",
            ).map { it[0] },
        )
        assertEquals(listOf("Bob", "Zoë new"), store.rows("SELECT name FROM favorites ORDER BY name").map { it[0] })
        assertEquals(listOf(listOf("New label")), store.rows("SELECT label FROM caller_labels"))
        assertEquals(emptyList<Any>(), store.rows("PRAGMA foreign_key_check"))
    }

    @Test
    fun oldDatabaseWithoutAnOrderLetsTheNextRefreshOrderEverything() {
        seed(3)
        store.run("INSERT INTO merged_call_seq VALUES ('$SYSTEM', 77, 1)")
        import()
        assertEquals(emptyList<Any>(), store.rows("SELECT * FROM merged_call_seq"))
    }

    @Test
    fun callsTheUserClearedMeanwhileDoNotComeBack() {
        seed(7)
        import(skipCalls = true)
        for (table in TABLES - setOf("favorites", "caller_labels")) {
            assertEquals(table, emptyList<Any>(), store.rows("SELECT * FROM $table"))
        }
        assertEquals(2, store.rows("SELECT * FROM favorites").size)
        assertEquals(1, store.rows("SELECT * FROM caller_labels").size)
    }

    @Test
    fun dataWeCannotCarryOverRefusesTheImport() {
        seed(7)
        legacy.run("CREATE TABLE future (x TEXT)")
        legacy.run("INSERT INTO future VALUES ('x')")
        assertThrows(LegacyImportException::class.java) { import() }
        legacy.run("DELETE FROM future")
        legacy.run("ALTER TABLE favorites ADD COLUMN colour TEXT")
        legacy.run("UPDATE favorites SET colour = 'red' WHERE id = 3")
        assertThrows(LegacyImportException::class.java) { import() }
        legacy.run("UPDATE favorites SET colour = NULL")
        import()
        assertBaseImported(7)
    }

    @Test
    fun aCopyThatDiffersIsRefused() {
        seed(5)
        store.run("CREATE TRIGGER spoil AFTER INSERT ON sip_call_transcript_segments BEGIN UPDATE sip_call_transcript_segments SET text = 'spoilt' WHERE seq = 1; END")
        assertThrows(LegacyImportException::class.java) { import() }
        assertEquals(emptyList<Any>(), store.rows("SELECT * FROM sip_call_logs"))
    }

    @Test
    fun transcriptRowsWithoutACallDoNotBlockTheImport() {
        seed(5)
        legacy.run("INSERT INTO sip_call_transcript_meta (call_id) VALUES (99)")
        assertEquals(1L, import()["sip_call_transcript_meta"])
        assertEquals("the orphan is not carried over", listOf(2L), store.rows("SELECT call_id FROM sip_call_transcript_meta").map { it[0] })
    }

    @Test
    fun orphanRowsAlreadyInTheStoreDoNotBlockOrAttachToTheImport() {
        seed(5)
        // Only reachable in an already-corrupt store (FK enforcement is per
        // connection), but the import must not fail forever or adopt them.
        store.run("PRAGMA foreign_keys = OFF")
        store.run("INSERT INTO sip_call_transcript_meta (call_id, actual) VALUES (2, 'orphan')")
        store.run("INSERT INTO sip_call_transcript_segments VALUES (2, 9, 'NEAR', 'FINAL', 'orphan', 0, 1)")
        store.run("INSERT INTO merged_call_seq (source, source_id, seq) VALUES ('$SIP', 2, 50)")
        store.run("PRAGMA foreign_keys = ON")

        import()

        assertBaseImported(5)
        assertEquals(1, store.rows("SELECT * FROM merged_call_seq WHERE source = '$SIP' AND source_id = 2").size)
        assertEquals(emptyList<Any>(), store.rows("PRAGMA foreign_key_check"))
    }

    @Test
    fun aFileThatWasNeverWrittenHasNothingToImport() {
        assertEquals(emptyMap<String, Long>(), import())
    }

    @Test
    fun aCrashAfterRenumberingExistingRowsRollsBackAndTheRerunHasNoDuplicates() {
        seed(7)
        store.run("INSERT INTO sip_call_logs (id, remote_number, remote_name, account_id, account_label, direction, timestamp_ms, duration_sec) VALUES (1,'new1','','','','MISSED',1,0), (2,'new2','','','','MISSED',1,0)")
        store.run("INSERT INTO sip_call_transcript_meta (call_id, actual) VALUES (2, 'new')")
        store.run("INSERT INTO sip_call_transcript_segments VALUES (2, 1, 'NEAR', 'FINAL', 'new', 0, 1)")
        store.run("INSERT INTO merged_call_seq (source, source_id, seq) VALUES ('$SYSTEM', 77, 1), ('$SIP', 1, 2)")
        store.run("INSERT INTO favorites VALUES (3, 'Zoë new', '15550100', '')")
        store.run("INSERT INTO caller_labels VALUES ('15550100', 'New label', 9)")
        fun snapshot() = TABLES.associateWith { store.rows("SELECT * FROM $it ORDER BY 1") } +
            ("sqlite_sequence" to store.rows("SELECT * FROM sqlite_sequence ORDER BY name"))
        val before = snapshot()

        // Fails after the calls were renumbered, so the whole renumber must roll back.
        assertThrows(IllegalStateException::class.java) {
            import(failWhen = { it.startsWith("UPDATE sip_call_transcript_meta SET call_id") })
        }

        assertEquals("nothing of the failed run may stay", before, snapshot())
        import()
        assertEquals(
            listOf("+15550100", "sip:bob@example.org", "new1", "new2"),
            store.rows("SELECT remote_number FROM sip_call_logs ORDER BY id").map { it[0] },
        )
        assertEquals(
            "the new call keeps its own transcript",
            listOf(listOf("new2", "new")),
            store.rows(
                "SELECT c.remote_number, m.actual FROM sip_call_logs c" +
                    " JOIN sip_call_transcript_meta m ON m.call_id = c.id WHERE c.remote_number = 'new2'",
            ),
        )
        assertEquals(emptyList<Any>(), store.rows("PRAGMA foreign_key_check"))
    }

    @Test
    fun aKnownTableMissingARequiredColumnRefusesTheImport() {
        seed(5)
        legacy.run("DROP TABLE sip_call_transcript_segments")
        legacy.run(
            "CREATE TABLE sip_call_transcript_segments (call_id INTEGER NOT NULL, seq INTEGER NOT NULL," +
                " direction TEXT NOT NULL, kind TEXT NOT NULL, t_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL," +
                " PRIMARY KEY (call_id, seq))",
        )
        legacy.run("INSERT INTO sip_call_transcript_segments VALUES (2, 1, 'NEAR', 'FINAL', 0, 1)")

        assertThrows(LegacyImportException::class.java) { import() }

        for (table in TABLES) assertEquals(table, emptyList<Any>(), store.rows("SELECT * FROM $table"))
    }

    @Test
    fun aSameLengthSameTypeDifferenceIsRefused() {
        seed(5)
        // 'hello' and 'world' are both 5 characters: length alone cannot prove the copy.
        store.run(
            "CREATE TRIGGER spoil AFTER INSERT ON sip_call_transcript_segments" +
                " BEGIN UPDATE sip_call_transcript_segments SET text = 'world' WHERE seq = 1 AND text = 'hello'; END",
        )

        assertThrows(LegacyImportException::class.java) { import() }

        assertEquals(emptyList<Any>(), store.rows("SELECT * FROM sip_call_logs"))
        assertEquals(emptyList<Any>(), store.rows("SELECT * FROM sip_call_transcript_segments"))
    }

    @Test
    fun aVersionWithoutOptionalTablesLeavesThemEmpty() {
        seed(1)
        import()
        assertBaseImported(1)
        for (table in TABLES - setOf("sip_call_logs", "favorites")) {
            assertEquals(table, emptyList<Any>(), store.rows("SELECT * FROM $table"))
        }
    }

    private companion object {
        const val SIP = MergedSeqOrdering.SOURCE_SIP_CALL
        const val SYSTEM = "system_test"
        val TABLES = listOf(
            "sip_call_logs", "sip_call_transcript_meta", "sip_call_transcript_segments", "merged_call_seq",
            "screened_calls", "call_failures", "favorites", "caller_labels",
        )
    }
}
