package org.evensteven.phone.data

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.report.CrashCapture
import org.evensteven.phone.report.CrashRecord
import org.evensteven.phone.report.ProcessExitReader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * #851 Telemetry 2: the in-flight SIP call trace - schema, the pure reconcile
 * decisions, death reads and the report section. Host JVM: the SQLCipher store
 * itself is an instrumented concern (CallHistoryStoreInstrumentedTest,
 * OWED-run); the schema half mirrors the exact shipped DDL through JDBC sqlite
 * like [CallHistorySchemaTest], the decisions are pure like
 * [org.evensteven.phone.service.SipCallTransitionsTest].
 */
class SipCallTraceTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var path: Path
    private var connection: Connection? = null

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        path = Files.createTempFile("sip-call-trace", ".db")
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
    }

    private fun db(): Connection = checkNotNull(connection)

    private fun execAll(vararg statements: String) =
        db().createStatement().use { stmt -> statements.forEach(stmt::execute) }

    private fun columns(table: String): List<String> = db().createStatement().use { stmt ->
        stmt.executeQuery("PRAGMA table_info($table)").use { rs ->
            buildList { while (rs.next()) add(rs.getString(2)) }
        }
    }

    // ------------------------------------------------------------------ schema

    @Test
    fun freshStoreCreatesBothTraceTables() {
        for (table in listOf("sip_call_trace", "call_end_reason")) {
            db().createStatement().use { stmt ->
                stmt.executeQuery("SELECT COUNT(*) FROM $table").use { rs -> rs.next() }
            }
        }
        assertEquals(
            listOf(
                "call_id", "connected_at_ms", "boot_count", "version_code", "version_name",
                "remote_number", "remote_name", "account_id", "account_label", "direction",
                "name_source", "is_incoming",
            ),
            columns("sip_call_trace"),
        )
        assertEquals(listOf("call_id", "reason", "enriched"), columns("call_end_reason"))
        assertEquals("the trace tables ride along without a version bump", 2, CallHistorySchema.VERSION)
    }

    @Test
    fun preExistingV2StoreGainsTheTablesOnOpenReexecWithoutMigration() {
        // A database written by a build without the tables: same VERSION, so no
        // upgrade step runs; the store's onOpen re-exec is the only creator.
        execAll("DROP TABLE sip_call_trace", "DROP TABLE call_end_reason")
        val before = db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'").use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }
        assertFalse(before.contains("sip_call_trace"))
        assertFalse(before.contains("call_end_reason"))
        val kept = db().prepareStatement(
            "INSERT INTO sip_call_logs (remote_number, remote_name, account_id, account_label," +
                " direction, timestamp_ms, duration_sec) VALUES ('+15550100','Old','a','l','INCOMING',1,0)"
        ).use { stmt -> stmt.executeUpdate() }

        // Exactly what CallHistoryStore.onOpen re-runs on every open.
        execAll(CallHistorySchema.SIP_CALL_TRACE, CallHistorySchema.CALL_END_REASON)

        val after = db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'").use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }
        assertTrue(after.contains("sip_call_trace"))
        assertTrue(after.contains("call_end_reason"))
        db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT COUNT(*) FROM sip_call_logs").use { rs ->
                check(rs.next()); assertEquals(kept, rs.getInt(1))
            }
        }
    }

    @Test
    fun foreignKeyCascadeRemovesCallEndReasonWithItsHistoryRow() {
        db().createStatement().use { it.execute("PRAGMA foreign_keys = ON") }
        val id = db().prepareStatement(
            "INSERT INTO sip_call_logs (remote_number, remote_name, account_id, account_label," +
                " direction, timestamp_ms, duration_sec) VALUES ('+15550100','N','a','l','INCOMING',1,0)"
        ).use { stmt ->
            stmt.executeUpdate()
            db().createStatement().use { s ->
                s.executeQuery("SELECT last_insert_rowid()").use { rs -> check(rs.next()); rs.getLong(1) }
            }
        }
        db().prepareStatement("INSERT INTO call_end_reason (call_id, reason) VALUES (?, 'app stopped')").use { stmt ->
            stmt.setLong(1, id)
            stmt.executeUpdate()
        }
        db().prepareStatement("DELETE FROM sip_call_logs WHERE id IN (?)").use { stmt ->
            stmt.setLong(1, id)
            stmt.executeUpdate()
        }
        db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT COUNT(*) FROM call_end_reason").use { rs ->
                check(rs.next()); assertEquals(0, rs.getInt(1))
            }
        }
    }

    // ------------------------------------------------- pure reconcile decisions

    @Test
    fun sameBootAndBuildRecordsAppStopped() {
        assertEquals(
            TraceEnd.RECORD_APP_STOPPED,
            traceEndDecision(storedBoot = 7, currentBoot = 7, storedVersionCode = 42, currentVersionCode = 42),
        )
    }

    @Test
    fun bootMismatchRecordsPhoneRestarted() {
        assertEquals(
            TraceEnd.RECORD_PHONE_RESTARTED,
            traceEndDecision(storedBoot = 7, currentBoot = 9, storedVersionCode = 42, currentVersionCode = 42),
        )
        // a build change during the restart window never overrides the restart
        assertEquals(
            TraceEnd.RECORD_PHONE_RESTARTED,
            traceEndDecision(storedBoot = 7, currentBoot = 9, storedVersionCode = 41, currentVersionCode = 42),
        )
    }

    @Test
    fun versionMismatchDiscardsTheStaleTrace() {
        assertEquals(
            TraceEnd.DISCARD_UPDATE_DURING_CALL,
            traceEndDecision(storedBoot = 7, currentBoot = 7, storedVersionCode = 41, currentVersionCode = 42),
        )
    }

    @Test
    fun unknownBootFallsThroughToAppStopped() {
        assertEquals(
            TraceEnd.RECORD_APP_STOPPED,
            traceEndDecision(storedBoot = -1, currentBoot = 7, storedVersionCode = 42, currentVersionCode = 42),
        )
        assertEquals(
            TraceEnd.RECORD_APP_STOPPED,
            traceEndDecision(storedBoot = 7, currentBoot = -1, storedVersionCode = 42, currentVersionCode = 42),
        )
        // an unknown boot never discards: only a known build mismatch does
        assertEquals(
            TraceEnd.DISCARD_UPDATE_DURING_CALL,
            traceEndDecision(storedBoot = -1, currentBoot = -1, storedVersionCode = 41, currentVersionCode = 42),
        )
    }

    @Test
    fun unknownBuildCodesNeverDiscard() {
        assertEquals(
            TraceEnd.RECORD_APP_STOPPED,
            traceEndDecision(storedBoot = 7, currentBoot = 7, storedVersionCode = -1, currentVersionCode = 42),
        )
        assertEquals(
            TraceEnd.RECORD_APP_STOPPED,
            traceEndDecision(storedBoot = 7, currentBoot = 7, storedVersionCode = 42, currentVersionCode = -1),
        )
    }

    @Test
    fun stoppedOutgoingCallLogsFailedIncomingKeepsIncoming() {
        val outgoing = TraceRow(
            callId = "c1", connectedAtMs = 1L, bootCount = 7, versionCode = 42,
            remoteNumber = "+15550100", remoteName = "N", accountId = "a", accountLabel = "l",
            direction = "OUTGOING", nameSource = "UNKNOWN", isIncoming = 0,
        )
        assertEquals(CallDirection.FAILED, stoppedCallDirection(outgoing))
        val incoming = outgoing.copy(isIncoming = 1)
        assertEquals(CallDirection.INCOMING, stoppedCallDirection(incoming))
    }

    @Test
    fun enrichmentKeepsOnlyADeathInsideTheWindow() {
        val connectedAtMs = 100_000L
        val nowMs = 200_000L
        val exit = TraceDeath(connectedAtMs - 60_000L, "ANR")
        assertEquals("ANR", traceEnrichment(listOf(exit), connectedAtMs, nowMs))
        val before = exit.copy(atMs = connectedAtMs - 60_001L)
        assertNull(traceEnrichment(listOf(before), connectedAtMs, nowMs))
        val inside = exit.copy(atMs = connectedAtMs - 59_999L)
        assertEquals("ANR", traceEnrichment(listOf(inside), connectedAtMs, nowMs))
        val atConnect = exit.copy(atMs = connectedAtMs)
        assertEquals("ANR", traceEnrichment(listOf(atConnect), connectedAtMs, nowMs))
        val atNow = exit.copy(atMs = nowMs)
        assertEquals("ANR", traceEnrichment(listOf(atNow), connectedAtMs, nowMs))
        val afterNow = exit.copy(atMs = nowMs + 1L)
        assertNull(traceEnrichment(listOf(afterNow), connectedAtMs, nowMs))
        val crash = TraceDeath(connectedAtMs, "IllegalStateException")
        assertEquals("IllegalStateException", traceEnrichment(listOf(crash), connectedAtMs, nowMs))
    }

    // ------------------------------------------------------------- death reads

    private fun exitRecord(at: Long) = UnexpectedExitRecord(
        category = UnexpectedExitCategory.ANR, timestampMs = at, status = 0, importance = 100,
        buildVersion = "1.2.0", buildCode = 13, apiLevel = 36,
        frames = listOf("at a.B.c(B.kt:1)"),
    )

    private fun crashRecord(at: Long) = CrashRecord(
        buildVersion = "1.2.0", buildCode = 13, apiLevel = 36,
        errorClassSimpleName = "IllegalStateException", errorClassPackage = "java.lang",
        frames = listOf("at a.B.c(B.kt:1)"), timestampMs = at, crashLoopCounter = 1,
    )

    @Test
    fun optedOutReconcileReadsNoDeathFiles() {
        val dir = temp.newFolder()
        ProcessExitReader.writeWatermark(dir, atMs = 1234L, seeded = true)
        ProcessExitReader.writeExitRecordFile(dir, exitRecord(1_000L))
        CrashCapture.writeRecordFile(dir, crashRecord(2_000L))
        val before = dir.listFiles()!!.map { it.name to it.readText() }.toSet()
        assertEquals(emptyList<TraceDeath>(), readTraceDeaths(dir, optedIn = false))
        assertEquals(before, dir.listFiles()!!.map { it.name to it.readText() }.toSet())
    }

    @Test
    fun optedInReconcileReadsCategoriesOnly() {
        val dir = temp.newFolder()
        ProcessExitReader.writeExitRecordFile(dir, exitRecord(1_000L))
        CrashCapture.writeRecordFile(dir, crashRecord(2_000L))
        val deaths = readTraceDeaths(dir, optedIn = true)
        assertEquals(listOf("ANR", "IllegalStateException"), deaths.map { it.category })
        assertEquals(listOf(1_000L, 2_000L), deaths.map { it.atMs })
    }

    @Test
    fun optedInReconcileWithMissingFilesReadsNothing() {
        val dir = temp.newFolder()
        assertEquals(emptyList<TraceDeath>(), readTraceDeaths(dir, optedIn = true))
    }
}
