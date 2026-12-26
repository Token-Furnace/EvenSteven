package org.evensteven.phone.data

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * JDBC proof that a personal caller label survives a real close/reopen and that
 * the production key/gate/join still protect blank and sentinel numbers.
 *
 * Setup seeds the frozen production v1 schema (including caller_labels, which
 * EvenSteven's v1 CREATE_ALL creates) and then runs the REAL production
 * migration [CallHistorySchema.upgrade] from 1 to [CallHistorySchema.VERSION]
 * in one transaction, exactly as [CallHistoryStore]'s SQLiteOpenHelper does.
 * That upgrade is this tree's production migration entry point.
 *
 * AC3: every label write commits before restart(); restart() closes the
 * connection, nulls it and opens a fresh handle; all post-restart reads come
 * from that new handle only. A second close/reopen cycle proves durability.
 */
class CallerLabelRestartTest {
    private lateinit var path: Path
    private var connection: Connection? = null

    private val number = "+1 (555) 010-2000"
    private val otherNumber = "+1 (555) 010-2001"

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        path = Files.createTempFile("caller-label-restart", ".db")
        connection = DriverManager.getConnection("jdbc:sqlite:$path")
        try {
            connection!!.autoCommit = false
            // Frozen production v1 schema (#1fe77cf3e CREATE_ALL), minus the v2
            // additions the real upgrade below applies: sip_call_logs has no
            // cause column, favorites keeps pinned_line_key, and the v1 tables
            // include caller_labels.
            connection!!.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE TABLE sip_call_logs (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        remote_number TEXT NOT NULL,
                        remote_name TEXT NOT NULL,
                        account_id TEXT NOT NULL,
                        account_label TEXT NOT NULL,
                        direction TEXT NOT NULL,
                        timestamp_ms INTEGER NOT NULL,
                        duration_sec INTEGER NOT NULL,
                        name_source TEXT NOT NULL DEFAULT 'UNKNOWN'
                    )
                    """.trimIndent()
                )
                statement.execute(CallHistorySchema.FAVORITES)
                statement.execute(CallHistorySchema.CALLER_LABELS)
                statement.execute(CallHistorySchema.MERGED_CALL_SEQ)
                statement.execute(CallHistorySchema.TRANSCRIPT_META)
                statement.execute(CallHistorySchema.TRANSCRIPT_SEGMENTS)
                statement.execute("PRAGMA user_version = 1")
            }
            upgradeCallLog(connection!!, 1, CallHistorySchema.VERSION)
        } catch (t: Throwable) {
            runCatching { connection?.rollback() }
            throw t
        } finally {
            runCatching { connection?.autoCommit = true }
        }
    }

    @After
    fun tearDown() {
        runCatching { connection?.close() }
        connection = null
        runCatching { Files.deleteIfExists(path) }
        runCatching { Files.deleteIfExists(path.resolveSibling(path.fileName.toString() + "-journal")) }
        runCatching { Files.deleteIfExists(path.resolveSibling(path.fileName.toString() + "-wal")) }
    }

    /**
     * The production migration in the SQLiteOpenHelper shape: one transaction,
     * PRAGMA user_version only after every step succeeds, then restore
     * autoCommit. [CallHistoryStore.onUpgrade] calls
     * [CallHistorySchema.upgrade] with the same statement sequence.
     */
    private fun upgradeCallLog(conn: Connection, from: Int, to: Int) {
        conn.autoCommit = false
        try {
            CallHistorySchema.upgrade(from, to) { sql ->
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

    private fun db(): Connection = checkNotNull(connection)

    /** Mirrors UnifiedCallLogRepository.setLabel: production key, trimmed label,
      * delete on blank, INSERT OR REPLACE otherwise, committed before close. */
    private fun setLabel(conn: Connection, number: String, label: String) {
        val key = callerLabelKey(number)
        if (key.isEmpty()) return
        val cleanLabel = label.trim()
        conn.autoCommit = false
        try {
            if (cleanLabel.isEmpty()) {
                conn.prepareStatement("DELETE FROM caller_labels WHERE number_key = ?").use { stmt ->
                    stmt.setString(1, key)
                    stmt.executeUpdate()
                }
            } else {
                conn.prepareStatement(
                    "INSERT OR REPLACE INTO caller_labels (number_key, label, updated_ms) VALUES (?, ?, ?)"
                ).use { stmt ->
                    stmt.setString(1, key)
                    stmt.setString(2, cleanLabel)
                    stmt.setLong(3, 1L)
                    stmt.executeUpdate()
                }
            }
            conn.commit()
        } catch (t: Throwable) {
            runCatching { conn.rollback() }
            throw t
        } finally {
            conn.autoCommit = true
        }
    }

    /** Mirrors UnifiedCallLogRepository.labelFor: production key, keyed
      * SELECT ... LIMIT 1 on a fresh handle to the reopened file, and a blank
      * stored label reads null. */
    private fun labelForKey(number: String): String? {
        val key = callerLabelKey(number)
        if (key.isEmpty()) return null
        val fresh = DriverManager.getConnection("jdbc:sqlite:$path")
        val result = try {
            fresh.prepareStatement("SELECT label FROM caller_labels WHERE number_key = ? LIMIT 1").use { stmt ->
                stmt.setString(1, key)
                stmt.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }?.takeIf { it.isNotBlank() }
        } finally {
            fresh.close()
        }
        return result
    }

    private fun labelRows(conn: Connection): Map<String, String> =
        conn.createStatement().use { statement ->
            statement.executeQuery("SELECT number_key, label FROM caller_labels").use { rows ->
                buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) }
            }
        }

    private fun labelRowCount(conn: Connection, key: String): Int =
        conn.prepareStatement("SELECT COUNT(*) FROM caller_labels WHERE number_key = ?").use { stmt ->
            stmt.setString(1, key)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                rs.getInt(1)
            }
        }

    /** AC3: close, null the handle, open a new one; never reuse or carry a map. */
    private fun restart() {
        val previous = checkNotNull(connection) { "restart() should have a previous handle" }
        previous.close()
        connection = null
        val reopened = DriverManager.getConnection("jdbc:sqlite:$path")
        connection = reopened
        assertNotSame(previous, reopened)
    }

    private fun record(number: String) = UnifiedCallRecord(
        uniqueKey = "cell-$number",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM 1",
        remoteNumber = number,
        remoteName = "Caller",
        direction = CallDirection.INCOMING,
        timestampMs = 1L,
        durationSec = 0L,
    )

    private fun assertLabelApplied(number: String, labels: Map<String, String>, expected: String?) {
        val labeled = applyPersonalLabel(record(number), labels)
        if (expected == null) {
            assertNull(labeled.personalLabel)
        } else {
            assertEquals(expected, labeled.personalLabel)
        }
        // A personal label annotates; it never changes the row's name/provenance.
        assertEquals("Caller", labeled.remoteName)
        assertEquals(CallerNameSource.UNKNOWN, labeled.nameSource)
    }

    @Test
    fun labelSetBeforeRestartPersistsAndJoinStillProtectsBlankAndSentinelNumbers() {
        setLabel(db(), number, "  Alice  ")

        restart()

        val labels = labelRows(db()) // fresh handle only
        val key = callerLabelKey(number)
        assertTrue("label key $key should exist after restart, labels: $labels", labels.containsKey(key))
        assertEquals("Alice", labels[key])
        assertEquals("Alice", labelForKey(number))

        assertLabelApplied(number, labels, "Alice")
        assertLabelApplied("", labels, null)
        assertLabelApplied("-2", labels, null)
    }

    @Test
    fun labelSurvivesTwoRestartCycles() {
        setLabel(db(), number, "  Bob  ")

        restart()
        var labels = labelRows(db())
        assertEquals("Bob", labels[callerLabelKey(number)])
        assertLabelApplied(number, labels, "Bob")

        restart()
        labels = labelRows(db())
        assertEquals("Bob", labels[callerLabelKey(number)])
        assertLabelApplied(number, labels, "Bob")
    }

    @Test
    fun sentinelsAndBlankGetNoLabelAfterRestart() {
        setLabel(db(), number, "Alice")
        restart()

        val labels = labelRows(db())
        // Control: the real number still resolves, so the nulls are the gate,
        // not an empty map.
        assertLabelApplied(number, labels, "Alice")
        listOf("", "  ", "-1", "-2", "-3").forEach { hidden ->
            assertLabelApplied(hidden, labels, null)
        }
    }

    @Test
    fun plantedSentinelLabelIsBlockedByProductionGate() {
        // Plant labels under the production keys of the hidden sentinels so the
        // rows demonstrably exist; the gate, not row absence, must block them.
        setLabel(db(), "-1", "SentinelOne")
        setLabel(db(), "-2", "SentinelTwo")
        setLabel(db(), "-3", "SentinelThree")
        restart()

        val labels = labelRows(db())
        assertEquals("SentinelOne", labels[callerLabelKey("-1")])
        assertEquals("SentinelTwo", labels[callerLabelKey("-2")])
        assertEquals("SentinelThree", labels[callerLabelKey("-3")])

        listOf("-1", "-2", "-3").forEach { hidden ->
            val labeled = applyPersonalLabel(record(hidden), labels)
            assertNull(labeled.personalLabel)
            assertEquals("Caller", labeled.remoteName)
            assertEquals(CallerNameSource.UNKNOWN, labeled.nameSource)
        }
    }

    @Test
    fun blankLabelRowReadsNullViaKeyedSelectAfterDirectInsert() {
        val key = callerLabelKey(number)
        // Direct blank-row insert under the production key, as a corrupt/legacy
        // row could be; a fresh read must treat blank as no label.
        db().autoCommit = false
        try {
            db().prepareStatement(
                "INSERT OR REPLACE INTO caller_labels (number_key, label, updated_ms) VALUES (?, ?, ?)"
            ).use { stmt ->
                stmt.setString(1, key)
                stmt.setString(2, "")
                stmt.setLong(3, 1L)
                stmt.executeUpdate()
            }
            db().commit()
        } finally {
            db().autoCommit = true
        }

        restart()

        val labels = labelRows(db())
        assertTrue("blank row should still exist in the table, labels: $labels", labels.containsKey(key))
        assertEquals("", labels[key])
        assertNull("keyed SELECT should map a blank label to null", labelForKey(number))
        assertNull(applyPersonalLabel(record(number), labels).personalLabel)
        assertNull(labelForKey(otherNumber))
    }

    @Test
    fun setLabelBlankBranchDeletesRowAfterRestart() {
        setLabel(db(), number, "Alice")
        restart()
        assertEquals(1, labelRowCount(db(), callerLabelKey(number)))

        setLabel(db(), number, "") // production blank branch: DELETE, committed

        restart()
        val key = callerLabelKey(number)
        assertEquals(0, labelRowCount(db(), key))
        assertFalse("blank branch should have deleted $key, labels: ${labelRows(db())}", labelRows(db()).containsKey(key))
        assertNull(labelForKey(number))
        assertNull(applyPersonalLabel(record(number), labelRows(db())).personalLabel)
    }

    @Test
    fun crossNumberIsolationAfterRestart() {
        setLabel(db(), number, "Alice")
        restart()

        val labels = labelRows(db())
        val key = callerLabelKey(number)
        val otherKey = callerLabelKey(otherNumber)
        assertTrue("key $key should exist, labels: $labels", labels.containsKey(key))
        assertFalse("other key $otherKey should not exist, labels: $labels", labels.containsKey(otherKey))
        assertEquals("Alice", labelForKey(number))
        assertNull(labelForKey(otherNumber))
        assertLabelApplied(number, labels, "Alice")
        assertLabelApplied(otherNumber, labels, null)
    }

    @Test
    fun canonicalConvergenceAfterRestart() {
        val variants = arrayOf("+1 (555) 010-2000", "15550102000", "1-555-010-2000")
        val keys = variants.map { callerLabelKey(it) }
        assertEquals("production key should unify all variants", 1, keys.toSet().size)
        val canonical = keys.toSet().single()

        setLabel(db(), variants[0], "ConvergenceLabel")
        restart()

        val labels = labelRows(db())
        assertTrue("label should be stored under canonical key $canonical, labels: $labels", labels.containsKey(canonical))
        assertEquals("ConvergenceLabel", labels[canonical])
        assertEquals("ConvergenceLabel", labelForKey(variants[1]))
        assertEquals("ConvergenceLabel", labelForKey(variants[2]))
        assertLabelApplied(variants[1], labels, "ConvergenceLabel")
        assertLabelApplied(variants[2], labels, "ConvergenceLabel")
    }
}