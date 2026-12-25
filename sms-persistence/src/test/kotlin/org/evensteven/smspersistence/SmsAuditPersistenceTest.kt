package org.evensteven.smspersistence

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * R1 repair D persistence pins on real SQLite: the line column/binding follow
 * the existing migration patterns (pragma-guarded ADD COLUMN, idempotent
 * reopen), legacy pre-fix rows keep their NULL line and decode unknown-line
 * never guessed, same sender on different lines produces distinct audit rows
 * with the correct line, and Reject vs SilentReject store distinct decision
 * values.
 */
class SmsAuditPersistenceTest {

    private lateinit var path: Path
    private val connections = mutableListOf<Connection>()

    @Before
    fun setUp() {
        path = Files.createTempFile("sms-audit", ".db")
    }

    @After
    fun tearDown() {
        connections.forEach { runCatching { it.close() } }
        connections.clear()
        Files.deleteIfExists(path)
    }

    private fun connection(): Connection =
        DriverManager.getConnection("jdbc:sqlite:$path").also { connection ->
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout = 5000")
            }
            connections += connection
        }

    private fun store(): SqliteSmsStore = SqliteSmsStore(JdbcSqlDatabase(connection()))

    private fun auditRows(): List<Map<String, Any?>> =
        connection().createStatement().use { statement ->
            statement.executeQuery(
                "SELECT id, message_id, sender, decision, reason, timestamp_ms, line FROM sms_audit ORDER BY id",
            ).use { result ->
                val labels = (1..result.metaData.columnCount).map { result.metaData.getColumnLabel(it) }
                buildList {
                    while (result.next()) {
                        add(labels.associateWith { result.getObject(it) })
                    }
                }
            }
        }

    @Test
    fun sameSenderDifferentLinesDistinctAuditRowsCorrectLine() {
        val store = store()
        store.auditSmsDecision(
            SmsAuditEntry(
                messageId = "11", sender = "+15550100", decision = SmsDecision.BLOCKED,
                reason = "SPAM_LIST", timestampMs = 1L, line = "carrier:1",
            ),
        )
        store.auditSmsDecision(
            SmsAuditEntry(
                messageId = "12", sender = "+15550100", decision = SmsDecision.BLOCKED,
                reason = "SPAM_LIST", timestampMs = 2L, line = "carrier:2",
            ),
        )
        val rows = auditRows()
        assertEquals(2, rows.size)
        val decoded = rows.mapNotNull { SmsAuditEntry.fromStorage(it) }
        assertEquals(2, decoded.size)
        assertEquals("carrier:1", decoded[0].line)
        assertEquals("carrier:2", decoded[1].line)
        assertEquals("+15550100", decoded[0].sender)
        assertEquals("+15550100", decoded[1].sender)
        // distinct rows for the same sender on different lines
        assertEquals(setOf("carrier:1", "carrier:2"), decoded.map { it.line }.toSet())
    }

    @Test
    fun rejectAndSilentRejectStoreDistinctValues() {
        val store = store()
        store.auditSmsDecision(
            SmsAuditEntry(
                messageId = "21", sender = "+15550101", decision = SmsDecision.BLOCKED,
                reason = "EXPLICIT_DENY", timestampMs = 3L, line = "carrier:1",
            ),
        )
        store.auditSmsDecision(
            SmsAuditEntry(
                messageId = "22", sender = "+15550102", decision = SmsDecision.SILENT_REJECT,
                reason = "WITHHELD", timestampMs = 4L, line = "carrier:1",
            ),
        )
        store.auditSmsDecision(
            SmsAuditEntry(
                messageId = "23", sender = "+15550103", decision = SmsDecision.ALLOWED,
                reason = "explicit_allow", timestampMs = 5L, line = "carrier:1",
            ),
        )
        val rows = auditRows()
        assertEquals(3, rows.size)
        assertEquals("BLOCKED", rows[0]["decision"])
        assertEquals("SILENT_REJECT", rows[1]["decision"])
        assertEquals("ALLOWED", rows[2]["decision"])
        val decoded = rows.mapNotNull { SmsAuditEntry.fromStorage(it) }
        assertEquals(SmsDecision.BLOCKED, decoded[0].decision)
        assertEquals(SmsDecision.SILENT_REJECT, decoded[1].decision)
        assertEquals(SmsDecision.ALLOWED, decoded[2].decision)
    }

    @Test
    fun lineColumnBindingPersistsNullLine() {
        val store = store()
        store.auditSmsDecision(
            SmsAuditEntry(
                messageId = "31", sender = "+15550104", decision = SmsDecision.BLOCKED,
                reason = "SPAM_LIST", timestampMs = 6L,
            ),
        )
        val rows = auditRows()
        assertEquals(1, rows.size)
        assertNull(rows.single()["line"])
        assertNull(SmsAuditEntry.fromStorage(rows.single())?.line)
    }

    @Test
    fun legacyPrefixAuditTableMigratesLineColumnPreservingRows() {
        // Pre-fix schema: sms_audit without the line column, one legacy row.
        connection().createStatement().use { statement ->
            statement.execute(
                """CREATE TABLE sms_audit (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    message_id TEXT NOT NULL,
                    sender TEXT NOT NULL,
                    decision TEXT NOT NULL,
                    reason TEXT NOT NULL,
                    timestamp_ms INTEGER NOT NULL
                )""",
            )
            statement.execute(
                "INSERT INTO sms_audit (message_id, sender, decision, reason, timestamp_ms)" +
                    " VALUES ('41', '+15550105', 'BLOCKED', 'SPAM_LIST', 7)",
            )
        }
        val store = store() // migration runs on first open
        store.auditSmsDecision(
            SmsAuditEntry(
                messageId = "42", sender = "+15550106", decision = SmsDecision.SILENT_REJECT,
                reason = "UNKNOWN", timestampMs = 8L, line = "carrier:1",
            ),
        )
        val rows = auditRows()
        assertEquals(2, rows.size)
        val legacy = SmsAuditEntry.fromStorage(rows.first())
        assertEquals("41", legacy?.messageId)
        assertEquals(SmsDecision.BLOCKED, legacy?.decision)
        assertNull("legacy row keeps NULL line, unknown never guessed", legacy?.line)
        val fresh = SmsAuditEntry.fromStorage(rows.last())
        assertEquals("42", fresh?.messageId)
        assertEquals(SmsDecision.SILENT_REJECT, fresh?.decision)
        assertEquals("carrier:1", fresh?.line)
        // reopen is idempotent: no duplicate column, rows intact
        val reopened = store()
        assertEquals(2, reopened.let { auditRows().size })
    }
}
