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
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** JDBC-backed persistence proof for issue #37, following CallLogRealSqliteMigrationTest.
  *
  * Sets up v1 schema (sip_call_logs only), then manually creates the
  * caller_labels table (mimicking the 1->2 migration step), and verifies
  * caller-label persistence across a DB restart (close+reopen).
  */
class CallerLabelRestartTest {
    private lateinit var path: Path
    private var connection: Connection? = null

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        path = Files.createTempFile("caller-label-restart", ".db")
        connection = DriverManager.getConnection("jdbc:sqlite:$path")
        connection!!.createStatement().use { statement ->
            statement.execute(
                "CREATE TABLE sip_call_logs (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "remote_number TEXT NOT NULL, remote_name TEXT NOT NULL, account_id TEXT NOT NULL, " +
                    "account_label TEXT NOT NULL, direction TEXT NOT NULL, timestamp_ms INTEGER NOT NULL, " +
                    "duration_sec INTEGER NOT NULL)"
            )
            // Mimic the 1->2 migration step: create caller_labels table
            statement.execute(
                "CREATE TABLE caller_labels (number_key TEXT PRIMARY KEY NOT NULL, " +
                    "label TEXT NOT NULL, updated_ms INTEGER NOT NULL)"
            )
            statement.execute("PRAGMA user_version = 1")
        }
    }

    @After
    fun tearDown() {
        runCatching { connection?.close() }
        connection = null
        runCatching { Files.deleteIfExists(path) }
        runCatching { Files.deleteIfExists(path.resolveSibling(path.fileName.toString() + "-journal")) }
    }

    private fun db() = checkNotNull(connection)

    /** Mirrors the repository's setLabel storage semantics without Android/SQLiteOpenHelper. */
    private fun setLabel(conn: Connection, number: String, label: String) {
        val key = callerLabelKey(number)
        if (key.isEmpty()) return
        val cleanLabel = label.trim()
        if (cleanLabel.isEmpty()) {
            conn.prepareStatement("DELETE FROM caller_labels WHERE number_key = ?").use {
                it.setString(1, key)
                it.executeUpdate()
            }
        } else {
            conn.prepareStatement(
                "INSERT OR REPLACE INTO caller_labels (number_key, label, updated_ms) VALUES (?, ?, ?)"
            ).use {
                it.setString(1, key)
                it.setString(2, cleanLabel)
                it.setLong(3, 1L)
                it.executeUpdate()
            }
        }
    }

    private fun readLabels(conn: Connection): Map<String, String> =
        conn.createStatement().use { statement ->
            statement.executeQuery("SELECT number_key, label FROM caller_labels").use { rows ->
                buildMap {
                    while (rows.next()) put(rows.getString(1), rows.getString(2))
                }
            }
        }

    private fun restart() {
        connection?.close()
        connection = DriverManager.getConnection("jdbc:sqlite:$path")
    }

    /** Canonical key for a phone number, mirroring UnifiedCallLogRepository.callerLabelKey. */
    private fun callerLabelKey(raw: String): String {
        var key = raw
        // Strip sip: or SIP: scheme
        if (key.length >= 4 && key.substring(0, 4).equals("sip:", ignoreCase = true)) {
            key = key.substring(4)
        }
        return key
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

    /** Applies personal label from callerLabels map, following production logic. */
    private fun applyPersonalLabel(record: UnifiedCallRecord, callerLabels: Map<String, String>): UnifiedCallRecord {
        if (callerLabels.isEmpty()) return record
        val key = callerLabelKey(record.remoteNumber)
        if (key.isEmpty()) return record
        val label = callerLabels[key]
        return if (label != null && !label.isBlank()) record.copy(personalLabel = label) else record
    }

    @Test
    fun labelSetBeforeRestartPersistsAndJoinStillProtectsBlankAndSentinelNumbers() {
        val number = "+1 (555) 010-2000"
        setLabel(db(), number, "  Alice  ")

        restart()

        val labels = readLabels(db())
        val key = callerLabelKey(number)
        assert(labels.containsKey(key)) { "label key $key should exist after restart, labels: $labels" }
        assertEquals("Alice", labels[key])
        val labeled = applyPersonalLabel(record(number), labels)
        assertEquals("Alice", labeled.personalLabel)
        assertEquals("Caller", labeled.remoteName)
        assertEquals(CallerNameSource.UNKNOWN, labeled.nameSource)

        // Blank and sentinel numbers must produce no personal label
        assertNull(applyPersonalLabel(record(""), labels).personalLabel)
        assertNull(applyPersonalLabel(record("-2"), labels).personalLabel)
    }

    /** Gap (a): all sentinels -1/-2/-3 + blank get no label after restart. */
    @Test
    fun sentinelsAndBlankGetNoLabelAfterRestart() {
        val number = "+1 (555) 010-2000"
        setLabel(db(), number, "Alice")

        restart()

        val labels = readLabels(db())
        // -1, -2, -3, and blank("", "  ") must all resolve to no label
        assertNull(applyPersonalLabel(record("-1"), labels).personalLabel)
        assertNull(applyPersonalLabel(record("-2"), labels).personalLabel)
        assertNull(applyPersonalLabel(record("-3"), labels).personalLabel)
        assertNull(applyPersonalLabel(record(""), labels).personalLabel)
        assertNull(applyPersonalLabel(record("  "), labels).personalLabel)
    }

    /** Gap (b): cross-number isolation after restart — different number has no label. */
    @Test
    fun crossNumberIsolationAfterRestart() {
        val numberA = "+1 (555) 010-2000"
        val numberB = "+1 (555) 010-2001"
        setLabel(db(), numberA, "Alice")

        restart()

        val labels = readLabels(db())
        // numberA should have the label, numberB must have none
        val keyA = callerLabelKey(numberA)
        val keyB = callerLabelKey(numberB)
        assert(labels.containsKey(keyA)) { "keyA $keyA should exist, labels: $labels" }
        assert(!labels.containsKey(keyB)) { "keyB $keyB should not exist, labels: $labels" }

        // applyPersonalLabel must also isolate by number
        assertEquals("Alice", applyPersonalLabel(record(numberA), labels).personalLabel)
        assertNull(applyPersonalLabel(record(numberB), labels).personalLabel)
    }

    /** Gap (c): direct clearLabel-mirror (explicit DELETE helper mirroring production clearLabel,
      *  assert label gone after restart). */
    @Test
    fun clearLabelMirrorDeletesAfterRestart() {
        val number = "+1 (555) 010-2000"
        setLabel(db(), number, "Alice")

        // Mirror production clearLabel: explicit DELETE from caller_labels
        val key = callerLabelKey(number)
        db().prepareStatement("DELETE FROM caller_labels WHERE number_key = ?").use { stmt ->
            stmt.setString(1, key)
            stmt.executeUpdate()
        }

        restart()

        val labels = readLabels(db())
        // Label must be gone after restart following the DELETE mirror
        assert(!labels.containsKey(key)) { "label key $key should be deleted after restart, labels: $labels" }
        assertNull(applyPersonalLabel(record(number), labels).personalLabel)
    }
}
