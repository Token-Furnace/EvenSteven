package org.evensteven.phone.data

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.NearWriteUp
import org.evensteven.phone.model.WriteUpFailure
import org.evensteven.phone.model.WriteUpInfo
import org.evensteven.phone.service.JdbcHistorySql
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Real-SQLite (JDBC) proof for the encrypted call-history schema
 * ([CallHistorySchema]): the CHECKs, FK cascade, transaction atomicity and
 * append-only id/seq semantics must survive the move off the old plaintext
 * store, because the repository code no longer has a migration test to lean
 * on (#851 no-backcompat removed it).
 *
 * Host-JVM: the actual SQLCipher encryption is an instrumented concern
 * (CallHistoryStoreInstrumentedTest, OWED-run); this test mirrors the exact
 * shipped DDL strings, not a retyped copy.
 */
class CallHistorySchemaTest {

    private lateinit var path: Path
    private var connection: Connection? = null

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        path = Files.createTempFile("callhistory-schema", ".db")
        connection = DriverManager.getConnection("jdbc:sqlite:$path").also { conn ->
            conn.createStatement().use { stmt ->
                CallHistorySchema.CREATE_ALL.forEach(stmt::execute)
            }
        }
    }

    @After
    fun tearDown() {
        runCatching { connection?.close() }
        connection = null
        runCatching { Files.deleteIfExists(path) }
        runCatching { Files.deleteIfExists(path.resolveSibling(path.fileName.toString() + "-journal")) }
    }

    private fun db(): Connection = checkNotNull(connection)

    private fun count(table: String): Int =
        db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT COUNT(*) FROM $table").use { rs ->
                check(rs.next())
                rs.getInt(1)
            }
        }

    private fun execAll(vararg statements: String) =
        db().createStatement().use { stmt -> statements.forEach(stmt::execute) }

    private fun tableShape(): Map<String, List<String>> = db().createStatement().use { stmt ->
        val names = buildList {
            stmt.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'").use { while (it.next()) add(it.getString(1)) }
        }
        names.associateWith { name ->
            buildList {
                stmt.executeQuery("PRAGMA table_info($name)").use {
                    while (it.next()) add((2..6).joinToString("|") { c -> it.getString(c).orEmpty() })
                }
            }
        }
    }

    @Test
    fun upgradeFromVersionOneKeepsRowsAndEqualsAFreshStore() {
        val fresh = tableShape()
        // The schema that main builds with #992 created; frozen.
        execAll(
            "DROP TABLE sip_call_transcript_segments", "DROP TABLE sip_call_transcript_meta",
            "DROP TABLE screened_calls", "DROP TABLE call_failures", "DROP TABLE legacy_import_state",
            "DROP TABLE sip_call_logs",
            """
            CREATE TABLE sip_call_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT, remote_number TEXT NOT NULL,
                remote_name TEXT NOT NULL, account_id TEXT NOT NULL, account_label TEXT NOT NULL,
                direction TEXT NOT NULL, timestamp_ms INTEGER NOT NULL, duration_sec INTEGER NOT NULL,
                name_source TEXT NOT NULL DEFAULT 'UNKNOWN'
            )
            """,
            CallHistorySchema.TRANSCRIPT_META, CallHistorySchema.TRANSCRIPT_SEGMENTS,
        )
        val callId = insertSipCallRow()
        execAll("INSERT INTO sip_call_transcript_meta (call_id) VALUES ($callId)")

        CallHistorySchema.upgrade(1, CallHistorySchema.VERSION) { execAll(it) }

        assertEquals(fresh, tableShape())
        assertEquals(1, count("sip_call_logs"))
        assertEquals(1, count("sip_call_transcript_meta"))
    }

    @Test
    fun anOldNearWriteUpTableGainsSideAndFailureWithoutAVersionChange() {
        // The table an older build created, frozen: no side, no failure.
        execAll(
            """
            CREATE TABLE near_write_up (
                call_id    INTEGER PRIMARY KEY,
                state      TEXT    NOT NULL CHECK (state IN ('PENDING','DONE','FAILED')),
                audio_id   TEXT,
                attempts   INTEGER NOT NULL DEFAULT 0,
                next_frame INTEGER NOT NULL DEFAULT 0,
                resume_ms  INTEGER NOT NULL DEFAULT 0,
                end_ms     INTEGER,
                created_ms INTEGER NOT NULL,
                FOREIGN KEY (call_id) REFERENCES sip_call_logs(id) ON DELETE CASCADE
            )
            """,
        )
        val callId = insertSipCallRow()
        execAll("INSERT INTO near_write_up (call_id, state, audio_id, created_ms) VALUES ($callId, 'PENDING', 'a1', 42)")

        fun columns(): Set<String> = db().createStatement().use { stmt ->
            stmt.executeQuery("PRAGMA table_info(near_write_up)").use { rs ->
                buildSet { while (rs.next()) add(rs.getString(2)) }
            }
        }

        assertEquals(2, CallHistorySchema.VERSION)
        CallHistorySchema.ensureNearWriteUpColumns(columns()) { execAll(it) }
        // Opening again finds the columns and adds nothing.
        CallHistorySchema.ensureNearWriteUpColumns(columns()) { execAll(it) }

        // The existing row reads as the own side, with no failure.
        val tables = CallTranscriptTables(JdbcHistorySql(db()))
        val pending = tables.pending().single()
        assertEquals(callId, pending.callId)
        assertEquals(CaptionDirection.NEAR, pending.side)
        assertEquals(
            WriteUpInfo(NearWriteUp.PENDING),
            tables.states()[callId],
        )

        // And a new row can name the other person's side and a failure.
        val farCall = insertSipCallRow("+15550101")
        assertTrue(tables.bind(farCall, "a2", 0L, 100L, CaptionDirection.FAR))
        tables.giveUp(farCall, WriteUpFailure.TOO_OLD)
        assertEquals(
            WriteUpInfo(
                state = NearWriteUp.FAILED,
                side = CaptionDirection.FAR,
                failure = WriteUpFailure.TOO_OLD,
            ),
            tables.states()[farCall],
        )
    }

    @Test
    fun aVersionWithoutAStepIsRefusedRatherThanSkipped() {
        assertThrows(IllegalStateException::class.java) {
            CallHistorySchema.upgrade(CallHistorySchema.VERSION, CallHistorySchema.VERSION + 1) {}
        }
    }

    private fun insertSipCallRow(number: String = "+15550100"): Long =
        db().prepareStatement(
            "INSERT INTO sip_call_logs (remote_number, remote_name, account_id," +
                " account_label, direction, timestamp_ms, duration_sec)" +
                " VALUES (?, 'Name', 'acct', 'PBX', 'INCOMING', 1700000000000, 1)",
        ).use { stmt ->
            stmt.setString(1, number)
            stmt.executeUpdate()
            db().createStatement().use { s ->
                s.executeQuery("SELECT last_insert_rowid()").use { rs ->
                    check(rs.next())
                    rs.getLong(1)
                }
            }
        }

    private fun insertMeta(callId: Long) {
        db().prepareStatement(
            "INSERT INTO sip_call_transcript_meta (call_id, segment_count) VALUES (?, 1)",
        ).use { stmt ->
            stmt.setLong(1, callId)
            stmt.executeUpdate()
        }
    }

    private fun insertSegment(
        callId: Long,
        seq: Int,
        direction: String,
        kind: String,
        tMs: Long,
        endMs: Long,
    ) {
        db().prepareStatement(
            "INSERT INTO sip_call_transcript_segments" +
                " (call_id, seq, direction, kind, text, t_ms, end_ms) VALUES (?, ?, ?, ?, '', ?, ?)",
        ).use { stmt ->
            stmt.setLong(1, callId)
            stmt.setInt(2, seq)
            stmt.setString(3, direction)
            stmt.setString(4, kind)
            stmt.setLong(5, tMs)
            stmt.setLong(6, endMs)
            stmt.executeUpdate()
        }
    }

    @Test
    fun schemaCreatesEveryTableTheRepositoryReads() {
        for (table in listOf(
            "sip_call_logs", "favorites", "caller_labels", "merged_call_seq",
            "sip_call_transcript_meta", "sip_call_transcript_segments",
            "screened_calls", "call_failures", "legacy_import_state",
        )) {
            db().createStatement().use { stmt ->
                stmt.executeQuery("SELECT COUNT(*) FROM $table").use { rs -> rs.next() }
            }
        }
    }

    @Test
    fun foreignKeyCascadeDeletesTranscriptRowsWhenEnabled() {
        val conn = db()
        conn.createStatement().use { it.execute("PRAGMA foreign_keys = ON") }
        val callId = insertSipCallRow()
        insertMeta(callId)
        insertSegment(callId, 0, "NEAR", "FINAL", 0, 0)
        insertSegment(callId, 1, "FAR", "GAP", 100, 200)
        assertEquals(1, count("sip_call_transcript_meta"))
        assertEquals(2, count("sip_call_transcript_segments"))

        conn.prepareStatement("DELETE FROM sip_call_logs WHERE id = ?").use { stmt ->
            stmt.setLong(1, callId)
            stmt.executeUpdate()
        }

        assertEquals(0, count("sip_call_transcript_meta"))
        assertEquals(0, count("sip_call_transcript_segments"))
    }

    @Test
    fun foreignKeyCascadeIsPerConnectionControl() {
        // The pragma is per connection: with it OFF the parent delete leaves
        // the transcript rows (the repository's explicit deletes are primary).
        val conn = db()
        conn.createStatement().use { it.execute("PRAGMA foreign_keys = OFF") }
        val callId = insertSipCallRow()
        insertMeta(callId)
        insertSegment(callId, 0, "NEAR", "FINAL", 0, 0)

        conn.prepareStatement("DELETE FROM sip_call_logs WHERE id = ?").use { stmt ->
            stmt.setLong(1, callId)
            stmt.executeUpdate()
        }

        assertEquals(1, count("sip_call_transcript_meta"))
        assertEquals(1, count("sip_call_transcript_segments"))
    }

    @Test
    fun checkConstraintsRejectInvalidSegmentsAndAcceptValidOnes() {
        val callId = insertSipCallRow()
        assertThrows(SQLException::class.java) { insertSegment(callId, 99, "SIDEWAYS", "FINAL", 0, 0) }
        assertThrows(SQLException::class.java) { insertSegment(callId, 99, "NEAR", "PARTIAL", 0, 0) }
        assertThrows(SQLException::class.java) { insertSegment(callId, 99, "NEAR", "FINAL", -1, -1) }
        assertThrows(SQLException::class.java) { insertSegment(callId, 99, "NEAR", "FINAL", 10, 5) }

        insertSegment(callId, 100, "NEAR", "FINAL", 1, 1)
        insertSegment(callId, 101, "FAR", "GAP", 2, 7)
        assertEquals(2, count("sip_call_transcript_segments"))
    }

    @Test
    fun atomicityRollsBackCallRowAndMetaOnCheckViolation() {
        val conn = db()
        assertThrows(SQLException::class.java) {
            conn.autoCommit = false
            try {
                val callId = insertSipCallRow()
                insertMeta(callId)
                insertSegment(callId, 0, "NEAR", "FINAL", 0, 0)
                insertSegment(callId, 1, "NEAR", "FINAL", -1, -1) // CHECK violation
                conn.commit()
            } catch (t: Throwable) {
                runCatching { conn.rollback() }
                throw t
            } finally {
                conn.autoCommit = true
            }
        }
        assertEquals(0, count("sip_call_logs"))
        assertEquals(0, count("sip_call_transcript_meta"))
        assertEquals(0, count("sip_call_transcript_segments"))
    }

    @Test
    fun segmentsReadOrderReturnsInterleavedDirections() {
        val callId = insertSipCallRow()
        insertSegment(callId, 0, "NEAR", "FINAL", 0, 0)
        insertSegment(callId, 1, "FAR", "FINAL", 5, 5)
        insertSegment(callId, 2, "NEAR", "FINAL", 10, 10)
        insertSegment(callId, 3, "FAR", "FINAL", 15, 15)
        insertSegment(callId, 4, "NEAR", "FINAL", 20, 20)
        insertSegment(callId, 5, "FAR", "FINAL", 20, 20)

        val directions = db().prepareStatement(
            "SELECT direction FROM sip_call_transcript_segments WHERE call_id = ? ORDER BY t_ms, seq"
        ).use { stmt ->
            stmt.setLong(1, callId)
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }
        assertEquals(listOf("NEAR", "FAR", "NEAR", "FAR", "NEAR", "FAR"), directions)
    }

    @Test
    fun sipCallLogIdsAreAutoincrementAndNeverReused() {
        // #609 uses persisted insert order as primary display order and
        // TranscriptWriteGuard relies on a deleted id never being reused.
        val first = insertSipCallRow()
        val second = insertSipCallRow()
        db().createStatement().use { it.execute("DELETE FROM sip_call_logs WHERE id = $second") }
        val third = insertSipCallRow()
        assertEquals(first + 1, second)
        assertEquals(second + 1, third)
    }

    @Test
    fun mergedSeqIsUniquePerSourceRowAndAutoincrementNeverReused() {
        db().createStatement().use { stmt ->
            stmt.execute("INSERT INTO merged_call_seq (source, source_id) VALUES ('sip', 1)")
            val first = maxSeq()
            // UNIQUE(source, source_id): the duplicate is ignored, not duplicated.
            stmt.execute("INSERT OR IGNORE INTO merged_call_seq (source, source_id) VALUES ('sip', 1)")
            stmt.execute("INSERT INTO merged_call_seq (source, source_id) VALUES ('cellular', 1)")
            stmt.execute("DELETE FROM merged_call_seq WHERE source_id = 1 AND source = 'sip'")
            stmt.execute("INSERT INTO merged_call_seq (source, source_id) VALUES ('sip', 2)")
            // AUTOINCREMENT keeps sqlite_sequence monotonic: a deleted seq is
            // never handed out again (SQLite also advances the sequence past an
            // INSERT OR IGNORE conflict, so assert the property, not a number).
            assertTrue("deleted seq $first must never be reused, got ${maxSeq()}", maxSeq() > first)
        }
        assertEquals(2, count("merged_call_seq"))
    }

    private fun maxSeq(): Long = db().createStatement().use { stmt ->
        stmt.executeQuery("SELECT MAX(seq) FROM merged_call_seq").use { rs ->
            check(rs.next())
            rs.getLong(1)
        }
    }

    @Test
    fun callerLabelPrimaryKeyKeepsOneRowPerNumberKey() {
        db().createStatement().use { stmt ->
            stmt.execute(
                "INSERT OR REPLACE INTO caller_labels (number_key, label, updated_ms)" +
                    " VALUES ('+15550100', 'Alice', 1)"
            )
            stmt.execute(
                "INSERT OR REPLACE INTO caller_labels (number_key, label, updated_ms)" +
                    " VALUES ('+15550100', 'Alice edited', 2)"
            )
            stmt.executeQuery("SELECT label FROM caller_labels").use { rs ->
                check(rs.next())
                assertEquals("Alice edited", rs.getString(1))
            }
        }
        assertEquals(1, count("caller_labels"))
    }
}
