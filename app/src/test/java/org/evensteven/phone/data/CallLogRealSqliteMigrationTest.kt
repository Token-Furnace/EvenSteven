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
}
