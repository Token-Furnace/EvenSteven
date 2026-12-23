package org.evensteven.phone.data

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Before
import org.junit.Test

/**
 * Real-SQLite (JDBC, as in sms-persistence RealSqliteMigrationTest) proof for
 * issue #65 checkboxes 2-3: seed the frozen v1 schema, then require that a
 * supported [migrateCallLog] step preserves every row/id (including a
 * favorite's pinned_line_key), that an unsupported upgrade executes no SQL,
 * and that an interrupted upgrade inside one transaction rolls back whole.
 * The v1 DDL below mirrors UnifiedCallLogRepository.onCreate; v1 is shipped,
 * so it must never change - a future schema change adds a migration step.
 * SQLiteOpenHelper (not JDBC) owns the real app transaction at
 * UnifiedCallLogRepository.onUpgrade; this test mirrors that contract:
 * user_version advances only after every step succeeds, else rollback.
 */
class CallLogRealSqliteMigrationTest {
    private lateinit var path: Path
    private var connection: Connection? = null

    private val v1Ddl = listOf(
        """
        CREATE TABLE sip_call_logs (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            remote_number TEXT NOT NULL,
            remote_name TEXT NOT NULL,
            account_id TEXT NOT NULL,
            account_label TEXT NOT NULL,
            direction TEXT NOT NULL,
            timestamp_ms INTEGER NOT NULL,
            duration_sec INTEGER NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE favorites (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            name TEXT NOT NULL,
            number TEXT NOT NULL,
            pinned_line_key TEXT NOT NULL
        )
        """.trimIndent(),
    )

    private val expectedSipLogs = listOf(
        listOf("1", "+1-555-0100", "Alice SIP", "acct-1", "PBX One", "INCOMING", "1700000000000", "42"),
        listOf("2", "sip:bob@pbx.example", "Bob", "acct-2", "PBX Two", "OUTGOING", "1700000001000", "7"),
    )

    private val expectedFavorites = listOf(
        listOf("1", "Alice", "+15550100", "sip:acct-1"),
        listOf("2", "Bob", "sip:bob@pbx.example", ""),
        listOf("3", "Carol", "+15550200", "sip:acct-2"),
    )

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        path = Files.createTempFile("calllog-v1", ".db")
        connection = DriverManager.getConnection("jdbc:sqlite:$path").also { conn ->
            conn.createStatement().use { stmt ->
                v1Ddl.forEach(stmt::execute)
                stmt.execute(
                    "INSERT INTO sip_call_logs (remote_number, remote_name, account_id," +
                        " account_label, direction, timestamp_ms, duration_sec) VALUES" +
                        " ('+1-555-0100', 'Alice SIP', 'acct-1', 'PBX One', 'INCOMING', 1700000000000, 42)," +
                        " ('sip:bob@pbx.example', 'Bob', 'acct-2', 'PBX Two', 'OUTGOING', 1700000001000, 7)"
                )
                stmt.execute(
                    "INSERT INTO favorites (name, number, pinned_line_key) VALUES" +
                        " ('Alice', '+15550100', 'sip:acct-1')," +
                        " ('Bob', 'sip:bob@pbx.example', '')," +
                        " ('Carol', '+15550200', 'sip:acct-2')"
                )
                stmt.execute("PRAGMA user_version = 1")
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

    /** Mirrors SQLiteOpenHelper: one transaction, user_version only on success. */
    private fun upgrade(
        conn: Connection,
        from: Int,
        to: Int,
        steps: Map<Int, List<String>> = emptyMap(),
    ) {
        conn.autoCommit = false
        try {
            migrateCallLog(from, to, steps) { sql ->
                conn.createStatement().use { it.execute(sql) }
            }
            conn.createStatement().use { it.execute("PRAGMA user_version = $to") }
            conn.commit()
        } catch (t: Throwable) {
            runCatching { conn.rollback() }
            throw t
        } finally {
            conn.autoCommit = true
        }
    }

    private fun queryAll(conn: Connection, sql: String, columns: Int): List<List<String>> =
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs ->
                buildList {
                    while (rs.next()) {
                        add((1..columns).map { rs.getString(it) })
                    }
                }
            }
        }

    private fun sipLogs(conn: Connection) = queryAll(
        conn,
        "SELECT id, remote_number, remote_name, account_id, account_label, direction," +
            " timestamp_ms, duration_sec FROM sip_call_logs ORDER BY id",
        8,
    )

    private fun favorites(conn: Connection) = queryAll(
        conn,
        "SELECT id, name, number, pinned_line_key FROM favorites ORDER BY id",
        4,
    )

    private fun userVersion(conn: Connection): Int =
        queryAll(conn, "PRAGMA user_version", 1).single().single().toInt()

    private fun assertV1DataIntact(conn: Connection) {
        assertEquals(expectedSipLogs, sipLogs(conn))
        assertEquals(expectedFavorites, favorites(conn))
        assertEquals(1, userVersion(conn))
    }

    private fun count(conn: Connection, table: String): Int =
        queryAll(conn, "SELECT COUNT(*) FROM $table", 1).single().single().toInt()

    private fun storedLabel(conn: Connection, key: String): String? =
        conn.prepareStatement(
            "SELECT label FROM caller_labels WHERE number_key = ?"
        ).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { cursor ->
                if (cursor.next()) cursor.getString(1) else null
            }
        }

    private fun putLabel(conn: Connection, key: String, label: String) {
        conn.prepareStatement(
            "INSERT OR REPLACE INTO caller_labels (number_key, label, updated_ms) VALUES (?, ?, ?)"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, label)
            statement.setLong(3, 1L)
            statement.executeUpdate()
        }
    }

    private fun deleteLabel(conn: Connection, key: String) {
        conn.prepareStatement(
            "DELETE FROM caller_labels WHERE number_key = ?"
        ).use { statement ->
            statement.setString(1, key)
            statement.executeUpdate()
        }
    }

    @Test
    fun supportedMigrationPreservesIdsValuesAndPinnedLines() {
        val conn = db()
        upgrade(
            conn,
            from = 1,
            to = 2,
            steps = mapOf(
                1 to listOf(
                    "CREATE INDEX idx_favorites_number ON favorites(number)",
                    "CREATE INDEX idx_sip_call_logs_timestamp ON sip_call_logs(timestamp_ms)",
                )
            ),
        )
        assertEquals(expectedSipLogs, sipLogs(conn))
        assertEquals(expectedFavorites, favorites(conn))
        assertEquals(2, userVersion(conn))
        val indexes = queryAll(
            conn,
            "SELECT name FROM sqlite_master WHERE type = 'index'" +
                " AND name IN ('idx_favorites_number', 'idx_sip_call_logs_timestamp') ORDER BY name",
            1,
        ).map { it.single() }
        assertEquals(listOf("idx_favorites_number", "idx_sip_call_logs_timestamp"), indexes)
    }

    @Test
    fun unsupportedUpgradeExecutesNoSqlAndLeavesV1DataReadable() {
        val conn = db()
        val failure = assertThrows(IllegalStateException::class.java) {
            upgrade(conn, from = 1, to = 2)
        }
        assertEquals("Missing call log migration from 1 to 2", failure.message)
        assertV1DataIntact(conn)
        // Reopened file (an old build, or this state after rollback) still reads.
        val reopened = DriverManager.getConnection("jdbc:sqlite:$path")
        try {
            assertV1DataIntact(reopened)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun interruptedMigrationRollsBackEveryStatement() {
        val conn = db()
        assertThrows(Exception::class.java) {
            upgrade(
                conn,
                from = 1,
                to = 2,
                steps = mapOf(
                    1 to listOf(
                        "CREATE INDEX idx_favorites_number ON favorites(number)",
                        "INSERT INTO favorites (name, number, pinned_line_key)" +
                            " VALUES ('Ghost', '999', '')",
                        // Duplicate PK (id 1) deterministically fails mid-chain.
                        "INSERT INTO favorites (id, name, number, pinned_line_key)" +
                            " VALUES (1, 'Clash', '000', '')",
                    )
                ),
            )
        }
        assertV1DataIntact(conn)
        val indexes = queryAll(
            conn,
            "SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'idx_favorites_number'",
            1,
        )
        assertTrue(indexes.isEmpty())
    }

    @Test
    fun versionOneDatabaseMigratesToVersionTwoAndPreservesRows() {
        val conn = db()
        upgrade(conn, from = 1, to = 2, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)

        assertEquals(2, userVersion(conn))
        assertEquals(expectedSipLogs, sipLogs(conn))
        assertEquals(expectedFavorites, favorites(conn))
        assertEquals(0, count(conn, "caller_labels"))

        // Reopen: the migrated version and the version 1 rows are persisted.
        val reopened = DriverManager.getConnection("jdbc:sqlite:$path")
        try {
            assertEquals(2, userVersion(reopened))
            assertEquals(expectedSipLogs, sipLogs(reopened))
            assertEquals(expectedFavorites, favorites(reopened))
            assertEquals(0, count(reopened, "caller_labels"))
        } finally {
            reopened.close()
        }
    }

    @Test
    fun versionTwoDatabaseMigratesToVersionThreePreservingRowsLabelsAndAddingSources() {
        // #37 slice C: a v2 DB (no name_source column) upgrades in place —
        // every row/id/value and every caller label survives, pre-existing
        // rows decode with the column default UNKNOWN (provenance is never
        // invented for them), and a row written with a source keeps it
        // across a reopen.
        upgrade(db(), from = 1, to = 2, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)
        assertEquals(2, userVersion(db()))
        val labelKey = callerLabelKey("+1 (555) 010-2000")
        putLabel(db(), labelKey, "Alice")

        upgrade(db(), from = 2, to = 3, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)

        assertEquals(3, userVersion(db()))
        assertEquals(expectedSipLogs, sipLogs(db()))
        assertEquals(expectedFavorites, favorites(db()))
        assertEquals("Alice", storedLabel(db(), labelKey))
        fun sources(conn: Connection) = queryAll(
            conn,
            "SELECT name_source FROM sip_call_logs ORDER BY id",
            1,
        ).map { it.single() }
        assertEquals(listOf("UNKNOWN", "UNKNOWN"), sources(db()))

        // A post-v3 row written with an explicit source reads it back.
        db().createStatement().use { stmt ->
            stmt.execute(
                "INSERT INTO sip_call_logs (remote_number, remote_name, account_id," +
                    " account_label, direction, timestamp_ms, duration_sec, name_source) VALUES" +
                    " ('sip:carol@pbx.example', 'Carol', 'acct-1', 'PBX One', 'INCOMING', 1700000002000, 3, 'SIP_FROM')"
            )
        }

        // Reopen: version, rows, label, and sources are all persisted.
        runCatching { connection?.close() }
        connection = DriverManager.getConnection("jdbc:sqlite:$path")
        assertEquals(3, userVersion(db()))
        assertEquals(listOf("UNKNOWN", "UNKNOWN", "SIP_FROM"), sources(db()))
        assertEquals("Alice", storedLabel(db(), labelKey))
    }

    @Test
    fun versionOneDatabaseMigratesStraightToVersionThree() {
        // The real v1-user path: one onUpgrade(1, 3) runs both steps in a
        // single transaction (migrateCallLog flatMaps the per-version steps).
        upgrade(db(), from = 1, to = 3, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)

        assertEquals(3, userVersion(db()))
        assertEquals(expectedSipLogs, sipLogs(db()))
        assertEquals(expectedFavorites, favorites(db()))
        assertEquals(0, count(db(), "caller_labels"))
        val sources = queryAll(
            db(),
            "SELECT name_source FROM sip_call_logs ORDER BY id",
            1,
        ).map { it.single() }
        assertEquals(listOf("UNKNOWN", "UNKNOWN"), sources)
    }

    @Test
    fun callerLabelRoundTripsAndIsRemovedAfterReopen() {
        upgrade(db(), from = 1, to = 2, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)

        val key = callerLabelKey("+1 (555) 010-2000")
        assertEquals("15550102000", key)
        assertEquals(
            "alice@example.com",
            callerLabelKey("sip:Alice@Example.com")
        )

        putLabel(db(), key, "Alice")
        assertEquals("Alice", storedLabel(db(), key))

        // Reopen: the label must survive a normal process restart.
        runCatching { connection?.close() }
        connection = DriverManager.getConnection("jdbc:sqlite:$path")
        assertEquals("Alice", storedLabel(db(), key))

        deleteLabel(db(), key)
        runCatching { connection?.close() }
        connection = DriverManager.getConnection("jdbc:sqlite:$path")
        assertNull(storedLabel(db(), key))
        assertEquals(0, count(db(), "caller_labels"))
    }

    @Test
    fun personalLabelJoinsVisibleRowsAndClearsAfterRemoval() {
        // #37: through the real companion join (applyPersonalLabel) with labels
        // read back from the migrated store, mirroring readCallerLabels().
        // setLabel()/clearLabel() themselves need Android SQLiteOpenHelper +
        // ioScope and cannot run in this JDBC harness; the store write/delete
        // + reopen half is callerLabelRoundTripsAndIsRemovedAfterReopen above.
        upgrade(db(), from = 1, to = 2, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)

        val key = callerLabelKey("+1 (555) 010-2000")
        putLabel(db(), key, "Probable spam")

        val record = UnifiedCallRecord(
            uniqueKey = "cell_1",
            transportType = CallTransportType.CELLULAR,
            lineId = null,
            lineLabel = "SIM 1",
            remoteNumber = "+1 (555) 010-2000",
            remoteName = "Alice",
            direction = CallDirection.INCOMING,
            timestampMs = 1L,
            durationSec = 0L
        )
        val labels = storedLabel(db(), key)?.let { mapOf(key to it) } ?: emptyMap()
        val labeled = applyPersonalLabel(record, labels)
        assertEquals("Probable spam", labeled.personalLabel)
        // Annotation only: the label never becomes the name or its provenance.
        assertEquals("Alice", labeled.remoteName)
        assertEquals(CallerNameSource.UNKNOWN, labeled.nameSource)

        // Blank-number rows never receive a label.
        val blankNumber = record.copy(uniqueKey = "cell_2", remoteNumber = "")
        assertNull(applyPersonalLabel(blankNumber, labels).personalLabel)

        // Removal: delete the stored row, re-read, and the join yields nothing.
        deleteLabel(db(), key)
        val afterRemoval = storedLabel(db(), key)?.let { mapOf(key to it) } ?: emptyMap()
        assertTrue(afterRemoval.isEmpty())
        assertNull(applyPersonalLabel(record, afterRemoval).personalLabel)
    }

    @Test
    fun versionThreeDatabaseMigratesToVersionFourPreservingRowsAndAddingMergedSeq() {
        // #609 merged ordering: v3 -> v4 adds the empty merged_call_seq
        // table in place; every v3 row survives and the table persists.
        upgrade(db(), from = 1, to = 3, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)
        upgrade(db(), from = 3, to = 4, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)

        assertEquals(4, userVersion(db()))
        assertEquals(expectedSipLogs, sipLogs(db()))
        assertEquals(expectedFavorites, favorites(db()))
        assertEquals(0, count(db(), "merged_call_seq"))

        // A seq row written post-v4 reads back with its AUTOINCREMENT seq.
        db().createStatement().use { stmt ->
            stmt.execute(
                "INSERT INTO merged_call_seq (source, source_id) VALUES ('sip', 1), ('cellular', 7)"
            )
        }
        assertEquals(
            listOf(listOf("sip", "1", "1"), listOf("cellular", "7", "2")),
            queryAll(
                db(),
                "SELECT source, source_id, seq FROM merged_call_seq ORDER BY seq",
                3,
            ),
        )
    }

    @Test
    fun unknownNewerVersionIsRejectedBeforeAnyStatementRuns() {
        val conn = db()
        val seen = mutableListOf<String>()

        // DB_VERSION is 7, so a version 7 database has no further step: fail
        // before writing.
        assertThrows(IllegalStateException::class.java) {
            migrateCallLog(7, 8, UnifiedCallLogRepository.CALL_LOG_MIGRATIONS) { seen += it }
        }
        // A future database is never downgraded in place.
        assertThrows(IllegalArgumentException::class.java) {
            migrateCallLog(3, 2, UnifiedCallLogRepository.CALL_LOG_MIGRATIONS) { seen += it }
        }

        assertEquals(emptyList<String>(), seen)
        assertV1DataIntact(conn)
    }

    private fun insertSipCallRow(conn: Connection, remoteNumber: String = "+1-555-0999"): Long {
        conn.createStatement().use { stmt ->
            stmt.execute(
                "INSERT INTO sip_call_logs (remote_number, remote_name, account_id, " +
                    "account_label, direction, timestamp_ms, duration_sec, name_source) VALUES " +
                    "('$remoteNumber', 'Test', 'acct-9', 'PBX Test', 'INCOMING', 1700000009000, 5, 'UNKNOWN')"
            )
        }
        return conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT last_insert_rowid()").use { rs ->
                check(rs.next())
                rs.getLong(1)
            }
        }
    }

    private fun insertTranscriptMeta(conn: Connection, callId: Long) {
        conn.prepareStatement(
            "INSERT INTO sip_call_transcript_meta " +
                "(call_id, requested, actual, fallback_reason, evidence, rtf_summary, " +
                "gap_count, segment_count, truncated) VALUES (?, 'MOONSHINE', 'MOONSHINE', " +
                "NULL, 'probe ok', 'p50=0.10', 0, 2, 0)"
        ).use { stmt ->
            stmt.setLong(1, callId)
            stmt.executeUpdate()
        }
    }

    private fun insertTranscriptSegment(
        conn: Connection,
        callId: Long,
        seq: Int,
        direction: String,
        kind: String,
        text: String,
        tMs: Long,
        endMs: Long,
    ) {
        conn.prepareStatement(
            "INSERT INTO sip_call_transcript_segments " +
                "(call_id, seq, direction, kind, text, t_ms, end_ms) VALUES (?, ?, ?, ?, ?, ?, ?)"
        ).use { stmt ->
            stmt.setLong(1, callId)
            stmt.setInt(2, seq)
            stmt.setString(3, direction)
            stmt.setString(4, kind)
            stmt.setString(5, text)
            stmt.setLong(6, tMs)
            stmt.setLong(7, endMs)
            stmt.executeUpdate()
        }
    }

    @Test
    fun versionFourDatabaseMigratesToVersionFivePreservingRowsAndCreatingTranscriptTables() {
        val conn = db()
        upgrade(conn, from = 1, to = 4, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)
        assertEquals(4, userVersion(conn))

        // Two SIP rows created at v4.
        conn.createStatement().use { stmt ->
            stmt.execute(
                "INSERT INTO sip_call_logs (remote_number, remote_name, account_id, " +
                    "account_label, direction, timestamp_ms, duration_sec, name_source) VALUES " +
                    "('sip:carol@pbx.example', 'Carol', 'acct-1', 'PBX One', 'INCOMING', 1700000002000, 3, 'SIP_FROM')," +
                    "('sip:dave@pbx.example', 'Dave', 'acct-2', 'PBX Two', 'OUTGOING', 1700000003000, 9, 'UNKNOWN')"
            )
        }
        val beforeRows = sipLogs(conn)
        val beforeCount = count(conn, "sip_call_logs")

        upgrade(conn, from = 4, to = 5, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)

        assertEquals(5, userVersion(conn))
        assertEquals(beforeRows, sipLogs(conn))
        assertEquals(beforeCount, count(conn, "sip_call_logs"))
        assertEquals(0, count(conn, "sip_call_transcript_meta"))
        assertEquals(0, count(conn, "sip_call_transcript_segments"))

        // Reopen persists version, rows and empty transcript tables.
        runCatching { connection?.close() }
        connection = DriverManager.getConnection("jdbc:sqlite:$path")
        assertEquals(5, userVersion(db()))
        assertEquals(beforeRows, sipLogs(db()))
        assertEquals(0, count(db(), "sip_call_transcript_meta"))
        assertEquals(0, count(db(), "sip_call_transcript_segments"))
    }

    @Test
    fun versionOneDatabaseMigratesStraightToVersionFive() {
        val conn = db()
        upgrade(conn, from = 1, to = 5, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)

        assertEquals(5, userVersion(conn))
        assertEquals(expectedSipLogs, sipLogs(conn))
        assertEquals(expectedFavorites, favorites(conn))
        assertEquals(0, count(conn, "sip_call_transcript_meta"))
        assertEquals(0, count(conn, "sip_call_transcript_segments"))

        val reopened = DriverManager.getConnection("jdbc:sqlite:$path")
        try {
            assertEquals(5, userVersion(reopened))
            assertEquals(expectedSipLogs, sipLogs(reopened))
            assertEquals(0, count(reopened, "sip_call_transcript_meta"))
            assertEquals(0, count(reopened, "sip_call_transcript_segments"))
        } finally {
            reopened.close()
        }
    }

    @Test
    fun foreignKeyCascadeDeletesTranscriptRowsWhenEnabled() {
        val conn = db()
        upgrade(conn, from = 1, to = 5, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)
        conn.createStatement().use { it.execute("PRAGMA foreign_keys = ON") }

        val callId = insertSipCallRow(conn)
        insertTranscriptMeta(conn, callId)
        insertTranscriptSegment(conn, callId, 0, "NEAR", "FINAL", "hello", 0, 0)
        insertTranscriptSegment(conn, callId, 1, "FAR", "GAP", "", 100, 200)

        assertEquals(1, count(conn, "sip_call_transcript_meta"))
        assertEquals(2, count(conn, "sip_call_transcript_segments"))

        conn.prepareStatement("DELETE FROM sip_call_logs WHERE id = ?").use { stmt ->
            stmt.setLong(1, callId)
            stmt.executeUpdate()
        }

        assertEquals(0, count(conn, "sip_call_transcript_meta"))
        assertEquals(0, count(conn, "sip_call_transcript_segments"))
        conn.createStatement().use { rs ->
            rs.executeQuery("SELECT COUNT(*) FROM sip_call_logs WHERE id = $callId").use { c ->
                check(c.next())
                assertEquals(0, c.getInt(1))
            }
        }
    }

    @Test
    fun foreignKeyCascadeIsPerConnectionControl() {
        // Pragma is per-connection: without it, deleting the parent leaves
        // the transcript rows behind (no cascade).
        val conn = db()
        upgrade(conn, from = 1, to = 5, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)
        conn.createStatement().use { it.execute("PRAGMA foreign_keys = OFF") }

        val callId = insertSipCallRow(conn)
        insertTranscriptMeta(conn, callId)
        insertTranscriptSegment(conn, callId, 0, "NEAR", "FINAL", "hello", 0, 0)
        insertTranscriptSegment(conn, callId, 1, "FAR", "GAP", "", 100, 200)

        conn.prepareStatement("DELETE FROM sip_call_logs WHERE id = ?").use { stmt ->
            stmt.setLong(1, callId)
            stmt.executeUpdate()
        }

        assertEquals(1, count(conn, "sip_call_transcript_meta"))
        assertEquals(2, count(conn, "sip_call_transcript_segments"))
    }

    @Test
    fun checkConstraintsRejectInvalidSegmentsAndAcceptValidOnes() {
        val conn = db()
        upgrade(conn, from = 1, to = 5, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)
        val callId = insertSipCallRow(conn)

        fun attempt(direction: String, kind: String, tMs: Long, endMs: Long, seq: Int = 99) {
            conn.prepareStatement(
                "INSERT INTO sip_call_transcript_segments " +
                    "(call_id, seq, direction, kind, text, t_ms, end_ms) VALUES (?, ?, ?, ?, '', ?, ?)"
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

        assertThrows(SQLException::class.java) { attempt("SIDEWAYS", "FINAL", 0, 0) }
        assertThrows(SQLException::class.java) { attempt("NEAR", "PARTIAL", 0, 0) }
        assertThrows(SQLException::class.java) { attempt("NEAR", "FINAL", -1, -1) }
        assertThrows(SQLException::class.java) { attempt("NEAR", "FINAL", 10, 5) }

        // Valid FINAL and valid GAP both succeed (distinct PK seq).
        attempt("NEAR", "FINAL", 1, 1, seq = 100)
        attempt("FAR", "GAP", 2, 7, seq = 101)
        assertEquals(2, count(conn, "sip_call_transcript_segments"))
    }

    @Test
    fun atomicityRollsBackCallRowAndMetaOnCheckViolation() {
        val conn = db()
        upgrade(conn, from = 1, to = 5, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)
        val beforeCalls = count(conn, "sip_call_logs")

        assertThrows(SQLException::class.java) {
            conn.autoCommit = false
            try {
                val callId = insertSipCallRow(conn)
                insertTranscriptMeta(conn, callId)
                insertTranscriptSegment(conn, callId, 0, "NEAR", "FINAL", "hello", 0, 0)
                // CHECK-violating segment rolls back the whole batch.
                insertTranscriptSegment(conn, callId, 1, "NEAR", "FINAL", "bad", -1, -1)
                conn.commit()
            } catch (t: Throwable) {
                runCatching { conn.rollback() }
                throw t
            } finally {
                conn.autoCommit = true
            }
        }

        assertEquals(beforeCalls, count(conn, "sip_call_logs"))
        assertEquals(0, count(conn, "sip_call_transcript_meta"))
        assertEquals(0, count(conn, "sip_call_transcript_segments"))
    }

    @Test
    fun segmentsReadOrderReturnsInterleavedDirections() {
        val conn = db()
        upgrade(conn, from = 1, to = 5, steps = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS)
        val callId = insertSipCallRow(conn)

        insertTranscriptSegment(conn, callId, 0, "NEAR", "FINAL", "n0", 0, 0)
        insertTranscriptSegment(conn, callId, 1, "FAR", "FINAL", "f0", 5, 5)
        insertTranscriptSegment(conn, callId, 2, "NEAR", "FINAL", "n1", 10, 10)
        insertTranscriptSegment(conn, callId, 3, "FAR", "FINAL", "f1", 15, 15)
        insertTranscriptSegment(conn, callId, 4, "NEAR", "FINAL", "n2", 20, 20)
        insertTranscriptSegment(conn, callId, 5, "FAR", "FINAL", "f2", 20, 20)

        val directions = conn.prepareStatement(
            "SELECT direction FROM sip_call_transcript_segments WHERE call_id = ? ORDER BY t_ms, seq"
        ).use { stmt ->
            stmt.setLong(1, callId)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.getString(1))
                }
            }
        }

        assertEquals(
            listOf("NEAR", "FAR", "NEAR", "FAR", "NEAR", "FAR"),
            directions,
        )
    }

    @Test
    fun `a phone on main gains block reasons and keeps its call history`() = assertUpgradeToVersion7(from = 5)

    @Test
    fun `a phone that has the cause column gains block reasons too`() = assertUpgradeToVersion7(from = 6)

    private fun assertUpgradeToVersion7(from: Int) {
        val conn = db()
        val all = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS
        upgrade(conn, from = 1, to = from, steps = all)
        val before = sipLogs(conn)

        upgrade(conn, from = from, to = 7, steps = all)

        assertEquals(7, userVersion(conn))
        assertEquals(before, sipLogs(conn))
        assertEquals(0, count(conn, "screened_calls"))
        assertEquals(1, queryAll(conn, "PRAGMA table_info(sip_call_logs)", 2).count { it[1] == "cause" })
    }

    @Test
    fun `the cause column is not added twice`() {
        val alter = UnifiedCallLogRepository.CALL_LOG_MIGRATIONS.getValue(5).single()
        assertEquals(true, UnifiedCallLogRepository.isAppliedMigration(alter, hasCause = true))
        assertEquals(false, UnifiedCallLogRepository.isAppliedMigration(alter, hasCause = false))
    }
}
