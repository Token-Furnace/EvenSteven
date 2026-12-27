package org.evensteven.phone.data

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #1328 one-time renumber-by-wall-time on a REAL SQLite table: the plan's
 * UPDATE statements run row-by-row in ONE transaction exactly as
 * [UnifiedCallLogRepository] runs them, the marker row lands in the same
 * transaction, and every planner shape runs on the shipped
 * [CallHistorySchema.MERGED_CALL_SEQ] DDL (JDBC mirror, not a retyped copy).
 * `seq` is INTEGER PRIMARY KEY, so a plan that hands out numbers other rows
 * still have fails UNIQUE at the first such UPDATE; every new number starts
 * above the highest seq ever used (max of the table's MAX(seq) and
 * sqlite_sequence).
 */
class MergedSeqRenumberSqlTest {

    private lateinit var path: Path
    private var connection: Connection? = null
    private var updatesExecuted = 0

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        path = Files.createTempFile("mergedseq-renumber", ".db")
        connection = DriverManager.getConnection("jdbc:sqlite:$path").also { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute(CallHistorySchema.MERGED_CALL_SEQ)
                stmt.execute(CallHistorySchema.MERGED_CALL_SEQ_FIX)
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

    private fun key(source: String, id: Long) = MergedSeqKey(source, id.toString())

    /** The renumber UPDATE exactly as the repository runs it (pinned by a test below). */
    private val renumberUpdate = "UPDATE merged_call_seq SET seq = ? WHERE source = ? AND source_id = ?"

    // ------------------------------------------------------------------
    // mirror of the repository's publication (inserts, marker, renumber)
    // ------------------------------------------------------------------

    private fun seed(seqs: Map<MergedSeqKey, Long>) {
        db().prepareStatement(
            "INSERT INTO merged_call_seq (source, source_id, seq) VALUES (?, ?, ?)"
        ).use { ins ->
            seqs.forEach { (k, s) ->
                ins.setString(1, k.source)
                ins.setLong(2, k.sourceId.toLong())
                ins.setLong(3, s)
                ins.executeUpdate()
            }
        }
    }

    private fun readCallSeqs(): Map<MergedSeqKey, Long> =
        db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT source, source_id, seq FROM merged_call_seq").use { rs ->
                buildMap { while (rs.next()) put(MergedSeqKey(rs.getString(1), rs.getString(2)), rs.getLong(3)) }
            }
        }

    private fun tableMax(): Long = db().createStatement().use { stmt ->
        stmt.executeQuery("SELECT COALESCE(MAX(seq), 0) FROM merged_call_seq").use { rs ->
            check(rs.next()); rs.getLong(1)
        }
    }

    private fun sequenceMax(): Long = runCatching {
        db().createStatement().use { stmt ->
            stmt.executeQuery(
                "SELECT COALESCE(MAX(seq), 0) FROM sqlite_sequence WHERE name = 'merged_call_seq'"
            ).use { rs -> check(rs.next()); rs.getLong(1) }
        }
    }.getOrDefault(0L)

    /** Highest seq ever used in this table, exactly as the repository computes it. */
    private fun highWater(): Long = maxOf(tableMax(), sequenceMax())

    private fun fixDone(): Boolean = db().createStatement().use { stmt ->
        stmt.executeQuery(
            "SELECT flag FROM merged_call_seq_fix WHERE flag = '${CallHistorySchema.MERGED_CALL_SEQ_FIX_FLAG}'"
        ).use { rs -> rs.next() }
    }

    private fun writeMarker() {
        db().createStatement().use { stmt ->
            stmt.execute(
                "INSERT OR IGNORE INTO merged_call_seq_fix (flag) VALUES ('${CallHistorySchema.MERGED_CALL_SEQ_FIX_FLAG}')"
            )
        }
    }

    /**
     * One publication exactly like the adapter: tail-first inserts of the
     * newly seen pairs, marker read, plan decision, row-by-row UPDATEs in
     * ONE transaction with the marker in the same transaction when absent.
     * Returns the table's seqs after the publication.
     */
    private fun publication(
        encounter: List<Pair<MergedSeqKey, Long>>,
        nowMs: Long,
    ): Map<MergedSeqKey, Long> {
        val existingBefore = readCallSeqs()
        val newKeyList = MergedSeqOrdering.newKeysInAssignOrder(
            existingBefore.keys, encounter.map { it.first },
        )
        db().prepareStatement(
            "INSERT OR IGNORE INTO merged_call_seq (source, source_id) VALUES (?, ?)"
        ).use { ins ->
            newKeyList.forEach { k ->
                ins.setString(1, k.source)
                ins.setLong(2, k.sourceId.toLong())
                ins.executeUpdate()
            }
        }
        val seqs = readCallSeqs()
        val repaired = fixDone()
        val plan = when {
            !repaired -> MergedSeqOrdering.renumberByWallTimePlan(seqs, encounter, highWater())
            MergedSeqOrdering.hasOldArrival(newKeyList.toSet(), encounter, nowMs) ->
                MergedSeqOrdering.renumberByWallTimePlan(seqs, encounter, highWater())
            // #1328/#1321 self-heal: old key inserted but never renumbered is no
            // longer "new"; detect misplaced old-vs-recent by seq vs wall time.
            MergedSeqOrdering.hasMisplacedOldArrival(seqs, encounter, nowMs) ->
                MergedSeqOrdering.renumberByWallTimePlan(seqs, encounter, highWater())
            else -> emptyMap()
        }
        updatesExecuted = 0
        if (plan.isNotEmpty() || !repaired) {
            val conn = db()
            conn.autoCommit = false
            try {
                db().prepareStatement(renumberUpdate).use { up ->
                    plan.forEach { (k, newSeq) ->
                        up.setLong(1, newSeq)
                        up.setString(2, k.source)
                        up.setString(3, k.sourceId)
                        up.executeUpdate()
                        updatesExecuted++
                    }
                }
                if (!repaired) writeMarker()
                conn.commit()
            } catch (t: Throwable) {
                runCatching { conn.rollback() }
                throw t
            } finally {
                conn.autoCommit = true
            }
        }
        return readCallSeqs()
    }

    private fun display(
        encounter: List<Pair<MergedSeqKey, Long>>,
        seqs: Map<MergedSeqKey, Long>,
    ): List<Pair<MergedSeqKey, Long>> = MergedSeqOrdering.sortByMergedSeq(
        encounter, seqs, { it.first }, { it.second },
    )

    private fun assertNewestFirst(shown: List<Pair<MergedSeqKey, Long>>) {
        val times = shown.map { it.second }
        for (i in 1..times.lastIndex) {
            assertTrue(
                "row ${i - 1} newer than row $i",
                times[i - 1] >= times[i],
            )
        }
    }

    /** Saved wrong numbers of an updated phone: the misplaced block carries
     * the highest seqs above the newer rows below it. */
    private fun wrongDb(
        encounter: List<Pair<MergedSeqKey, Long>>,
        blockIds: LongRange,
        base: Long,
    ): Map<MergedSeqKey, Long> {
        val seqs = MergedSeqOrdering.assign(
            emptyMap(), encounter.map { it.first },
        ).toMutableMap()
        encounter.filter { it.first.source == "cellular" && it.first.sourceId.toLong() in blockIds }
            .forEachIndexed { i, pair -> seqs[pair.first] = base + i }
        return seqs
    }

    private fun dump(): List<String> = db().createStatement().use { stmt ->
        stmt.executeQuery("SELECT source, source_id, seq FROM merged_call_seq ORDER BY source, source_id").use { rs ->
            buildList { while (rs.next()) add("${rs.getString(1)}|${rs.getString(2)}|${rs.getLong(3)}") }
        }
    }

    private fun sequenceDump(): List<String> = runCatching {
        db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT name, seq FROM sqlite_sequence").use { rs ->
                buildList { while (rs.next()) add("${rs.getString(1)}|${rs.getLong(2)}") }
            }
        }
    }.getOrDefault(emptyList())

    private fun reopen() {
        runCatching { connection?.close() }
        connection = DriverManager.getConnection("jdbc:sqlite:$path")
    }

    // ------------------------------------------------------------------
    // shapes 330/200 cap raise, 328+128 misplaced, S25 233+88, S20 device
    // ------------------------------------------------------------------

    @Test
    fun capRaise330Over200OldOnesRenumberAgainByTimeOnRealTable() {
        val today = 1_770_000_000_000L
        val nowMs = today + 86_400_000L
        val cellular = (1L..330L).map { id ->
            val wall = if (id <= 130) 1_500_000_000_000L + id * 1_000_000L else today + id * 1_000L
            key("cellular", id) to wall
        }
        val sip = listOf(key("sip", 1L) to today + 900_000L)
        val encounter = sip + cellular.sortedByDescending { it.second }
        val preCellular = cellular.sortedByDescending { it.second }.take(200)
        publication(sip + preCellular, nowMs)
        assertTrue("marker written on first start", fixDone())
        val after = publication(encounter, nowMs)
        val shown = display(encounter, after)
        assertEquals(encounter.map { it.first }.toSet(), shown.map { it.first }.toSet())
        assertNewestFirst(shown)
        val ids = shown.filter { it.first.source == "cellular" }.map { it.first.sourceId.toLong() }
        assertEquals((330L downTo 1L).toList(), ids)
        val before = dump()
        val seqBefore = sequenceDump()
        publication(encounter, nowMs)
        assertEquals(0, updatesExecuted)
        assertEquals(before, dump())
        assertEquals(seqBefore, sequenceDump())
    }

    @Test
    fun s20Shape328With128MisplacedOneTimeRepairOnRealTable() {
        val today = 1_770_000_000_000L
        val nowMs = today + 86_400_000L
        val cellular = (1L..328L).map { id ->
            val wall = if (id <= 128) 1_500_000_000_000L + id * 1_000_000L else today + id * 1_000L
            key("cellular", id) to wall
        }
        val sip = (1L..80L).map { id -> key("sip", id) to today + 400_000L + id * 1_000L }
        val textsEra = (1L..120L).map { id ->
            val source = if (id % 2 == 0L) "carrier" else "voip"
            key(source, id) to 1_450_000_000_000L + id * 1_000_000L
        }
        val encounter = (sip + textsEra + cellular).sortedByDescending { it.second }
        seed(wrongDb(encounter, 1L..128L, 40_000L))
        val after = publication(encounter, nowMs)
        assertTrue(fixDone())
        val shown = display(encounter, after)
        assertEquals(encounter.map { it.first }.toSet(), shown.map { it.first }.toSet())
        assertNewestFirst(shown)
        val ids = shown.filter { it.first.source == "cellular" }.map { it.first.sourceId.toLong() }
        assertEquals((328L downTo 1L).toList(), ids)
        val before = dump()
        val seqBefore = sequenceDump()
        publication(encounter, nowMs)
        assertEquals(0, updatesExecuted)
        assertEquals(before, dump())
        assertEquals(seqBefore, sequenceDump())
    }

    @Test
    fun s25Shape233OldOnTopAnd88NewerAtEndRenumbersOnRealTable() {
        val today = 1_770_000_000_000L
        val nowMs = today + 86_400_000L
        val cellular = (1L..566L).map { id ->
            val wall = when {
                id in 88..320 -> 1_758_000_000_000L + id * 10_000L
                id >= 321 -> today + id * 1_000L
                else -> 1_500_000_000_000L + id
            }
            key("cellular", id) to wall
        }
        val sip = (1L..300L).map { id -> key("sip", id) to today + 500_000L + id * 1_000L }
        val encounter = (sip + cellular).sortedByDescending { it.second }
        val wrong = wrongDb(encounter, 88L..320L, 10_000L).toMutableMap()
        (479L..566L).forEachIndexed { i, id -> wrong[key("cellular", id)] = 900L + i }
        seed(wrong)
        val after = publication(encounter, nowMs)
        assertTrue(fixDone())
        val shown = display(encounter, after)
        assertEquals(encounter.map { it.first }.toSet(), shown.map { it.first }.toSet())
        assertNewestFirst(shown)
        val cellularShown = shown.filter { it.first.source == "cellular" }
        val newer88 = cellularShown.mapIndexed { i, p -> i to p }
            .filter { it.second.first.sourceId.toLong() in 479..566 }.map { it.first }
        val block = cellularShown.mapIndexed { i, p -> i to p }
            .filter { it.second.first.sourceId.toLong() in 88..320 }.map { it.first }
        assertTrue("88 newer rows above the old block", newer88.all { n -> block.all { b -> n < b } })
        val before = dump()
        publication(encounter, nowMs)
        assertEquals(0, updatesExecuted)
        assertEquals(before, dump())
    }

    @Test
    fun s20DeviceShape981RowsNewerAboveOlderAfterOneTimeRepair() {
        val today = 1_770_000_000_000L
        val nowMs = today + 86_400_000L
        val cellular = (1L..981L).map { id ->
            val wall = when {
                id in 147..274 -> 1_500_000_000_000L + id * 1_000_000L
                id >= 980 -> today - 2 * 86_400_000L + id * 1_000L
                else -> today - id * 1_000L
            }
            key("cellular", id) to wall
        }
        val sip = (1L..20L).map { id -> key("sip", id) to today + 300_000L + id * 1_000L }
        val encounter = (sip + cellular).sortedByDescending { it.second }
        val wrong = wrongDb(encounter, 147L..274L, 50_000L).toMutableMap()
        wrong[key("cellular", 980L)] = -1L
        wrong[key("cellular", 981L)] = -2L
        seed(wrong)
        val after = publication(encounter, nowMs)
        assertTrue(fixDone())
        val shown = display(encounter, after)
        assertEquals(encounter.map { it.first }.toSet(), shown.map { it.first }.toSet())
        assertTrue("981+ rows listed", shown.size >= 981)
        assertNewestFirst(shown)
        val cellularShown = shown.filter { it.first.source == "cellular" }
        val janMay = cellularShown.mapIndexed { i, p -> i to p }
            .filter { it.second.first.sourceId.toLong() in 147..274 }.map { it.first }
        val todayRows = cellularShown.mapIndexed { i, p -> i to p }
            .filter { it.second.first.sourceId.toLong() !in 147..274 && it.second.first.sourceId.toLong() < 980 }
            .map { it.first }
        assertTrue("Jan-May block below every today row", janMay.all { j -> todayRows.all { t -> t < j } })
        val twoDay = cellularShown.mapIndexed { i, p -> i to p }
            .filter { it.second.first.sourceId.toLong() >= 980 }.map { it.first }
        assertTrue("2-day-old rows below today rows", twoDay.all { d -> todayRows.all { t -> t < d } })
        assertTrue("2-day-old rows above Jan-May", twoDay.all { d -> janMay.all { j -> d < j } })
    }

    @Test
    fun idsAgainstDatesPlaceByTimeNotByIdOnRealTable() {
        val today = 1_770_000_000_000L
        val nowMs = today + 86_400_000L
        val encounter = listOf(
            key("cellular", 1L) to today - 4_000L,
            key("cellular", 2L) to today - 3_000L,
            key("cellular", 3L) to today - 2_000L,
            key("cellular", 4L) to today - 1_000L,
        )
        val wrong = mapOf(
            key("cellular", 1L) to 4L,
            key("cellular", 2L) to 3L,
            key("cellular", 3L) to 2L,
            key("cellular", 4L) to 1L,
        )
        seed(wrong)
        val after = publication(encounter, nowMs)
        val shown = display(encounter, after).map { it.first }
        assertEquals(
            listOf(key("cellular", 4L), key("cellular", 3L), key("cellular", 2L), key("cellular", 1L)),
            shown,
        )
    }

    // ------------------------------------------------------------------
    // transaction safety, marker persistence, clock jump, #1334 exception
    // ------------------------------------------------------------------

    @Test
    fun killMidRenumberRollsBackMarkerAndRetriesNextStart() {
        val today = 1_770_000_000_000L
        val nowMs = today + 86_400_000L
        val encounter = listOf(
            key("sip", 1L) to today + 1_000L,
            key("cellular", 1L) to today,
            key("cellular", 2L) to today - 1_000L,
        )
        seed(wrongDb(encounter, 1L..2L, 100L))
        val seqs = readCallSeqs()
        val plan = MergedSeqOrdering.renumberByWallTimePlan(seqs, encounter, highWater())
        assertTrue("broken table must plan a renumber", plan.isNotEmpty())
        val before = dump()
        val conn = db()
        conn.autoCommit = false
        try {
            db().prepareStatement(renumberUpdate).use { up ->
                val entry = plan.entries.first()
                up.setLong(1, entry.value)
                up.setString(2, entry.key.source)
                up.setString(3, entry.key.sourceId)
                up.executeUpdate()
            }
            throw SQLException("kill mid-transaction")
        } catch (t: Throwable) {
            runCatching { conn.rollback() }
            if (t !is SQLException) throw t
        } finally {
            conn.autoCommit = true
        }
        assertEquals("rolled back renumber", before, dump())
        assertFalse("marker rolled back with the renumber", fixDone())
        // Next start retries the one-time repair.
        val after = publication(encounter, nowMs)
        assertTrue(fixDone())
        assertTrue(updatesExecuted > 0)
        val shown = display(encounter, after)
        assertNewestFirst(shown)
    }

    @Test
    fun markerPersistsAcrossRestartSecondStartWritesNothing() {
        val today = 1_770_000_000_000L
        val nowMs = today + 86_400_000L
        val encounter = listOf(
            key("sip", 1L) to today + 1_000L,
            key("cellular", 1L) to today,
        )
        publication(encounter, nowMs)
        assertTrue(fixDone())
        reopen()
        assertTrue("marker survives the restart", fixDone())
        val before = dump()
        val seqBefore = sequenceDump()
        publication(encounter, nowMs)
        assertEquals(0, updatesExecuted)
        assertEquals(before, dump())
        assertEquals(seqBefore, sequenceDump())
    }

    @Test
    fun clockJumpBackThreeDaysFiveNewCallsStayOnTop() {
        val today = 1_770_000_000_000L
        val nowMs = today + 86_400_000L
        val existing = listOf(
            key("sip", 1L) to today + 2_000L,
            key("cellular", 1L) to today + 1_000L,
            key("cellular", 2L) to today,
        )
        publication(existing, nowMs)
        assertTrue(fixDone())
        val jumpedNow = today - 3 * 86_400_000L
        val fresh = (1L..5L).map { id -> key("cellular", 100L + id) to jumpedNow - 3_600_000L + id * 60_000L }
        val encounter = existing + fresh
        val before = dump()
        val after = publication(encounter, jumpedNow)
        assertEquals("clock jump back must not renumber", 0, updatesExecuted)
        val shown = display(encounter, after)
        val topFive = shown.take(5).map { it.first }.toSet()
        assertEquals(fresh.map { it.first }.toSet(), topFive)
        val oldBefore = before.map { it.substringBeforeLast('|') to it.substringAfterLast('|') }
        val oldAfter = dump().map { it.substringBeforeLast('|') to it.substringAfterLast('|') }
        existing.map { it.first.source + "|" + it.first.sourceId }.forEach { row ->
            assertEquals(oldBefore.first { it.first == row }.second, oldAfter.first { it.first == row }.second)
        }
    }

    @Test
    fun appNotOpenedThreeDaysOldRowsPlaceByTimeAgain() {
        val today = 1_770_000_000_000L
        val nowMs = today + 86_400_000L
        val todayRows = listOf(
            key("sip", 1L) to today + 1_000L,
            key("cellular", 1L) to today,
        )
        publication(todayRows, nowMs)
        assertTrue(fixDone())
        val closedRows = (1L..3L).map { id -> key("cellular", 10L + id) to today - (3 - id) * 86_400_000L - 3_600_000L }
        val encounter = todayRows + closedRows
        val after = publication(encounter, nowMs)
        assertTrue("old rows must renumber again by time", updatesExecuted > 0)
        val shown = display(encounter, after)
        assertEquals(encounter.map { it.first }.toSet(), shown.map { it.first }.toSet())
        assertNewestFirst(shown)
        val closedPos = closedRows.map { p -> shown.indexOfFirst { it.first == p.first } }
        val todayPos = todayRows.map { p -> shown.indexOfFirst { it.first == p.first } }
        assertTrue("old rows below today's", closedPos.all { c -> todayPos.all { t -> t < c } })
        val before = dump()
        publication(encounter, nowMs)
        assertEquals(0, updatesExecuted)
        assertEquals(before, dump())
    }

    @Test
    fun restoredOldCallLaterPlacedByTimeNotOnTop() {
        val today = 1_770_000_000_000L
        val nowMs = today + 86_400_000L
        val todayRows = listOf(
            key("sip", 7L) to today + 10_000L,
            key("cellular", 1L) to today + 1_000L,
            key("cellular", 2L) to today,
        )
        publication(todayRows, nowMs)
        assertTrue(fixDone())
        val restored = key("cellular", 900L) to today - 30 * 86_400_000L
        val encounter = todayRows + restored
        val after = publication(encounter, nowMs)
        assertTrue("restored old call must renumber again by time", updatesExecuted > 0)
        val shown = display(encounter, after).map { it.first }
        val at = shown.indexOf(restored.first)
        assertTrue("restored call not on top", at > 0)
        todayRows.map { it.first }.forEach { assertTrue("newer call above restored", shown.indexOf(it) < at) }
        assertNewestFirst(display(encounter, after))
        val before = dump()
        publication(encounter, nowMs)
        assertEquals(0, updatesExecuted)
        assertEquals(before, dump())
    }

    @Test
    fun over2000RowsFirstStartRenumbersInOneTransaction() {
        val today = 1_770_000_000_000L
        val nowMs = today + 86_400_000L
        val cellular = (1L..2200L).map { id -> key("cellular", id) to today - id * 1_000L }
        val sip = (1L..50L).map { id -> key("sip", id) to today + 1_000_000L + id }
        val encounter = sip + cellular
        val after = publication(encounter, nowMs)
        assertTrue(fixDone())
        assertEquals(encounter.map { it.first }.distinct().size, updatesExecuted)
        val shown = display(encounter, after)
        assertEquals(encounter.map { it.first }.toSet(), shown.map { it.first }.toSet())
        assertNewestFirst(shown)
        val before = dump()
        publication(encounter, nowMs)
        assertEquals(0, updatesExecuted)
        assertEquals(before, dump())
    }

    @Test
    fun failedRenumberLeavesALogLineWithoutNumbersOrNames() {
        val source = listOf(
            File("src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
            File("app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
        ).first { it.exists() }.readText()
        val block = source.substringAfter("private fun assignMergedCallSeqs(")
            .substringBefore("private fun assignMergedCallSeqsChecked(")
        assertTrue("failure must log", block.contains("Log.w("))
        assertTrue(
            "log line must be the fixed message",
            block.contains("Log.w(TAG, \"merged call seq assignment failed; recents falls back to time order\")"),
        )
    }

    @Test
    fun repositoryStillRenumbersWithThisUpdateStatementAndMarkerSameTransaction() {
        val source = listOf(
            File("src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
            File("app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
        ).first { it.exists() }.readText()
        val block = source.substringAfter("if (plan.isNotEmpty() || !repaired) {")
            .substringBefore("seqs = seqs + plan")
        assertTrue("renumber transaction must update by (source, source_id)", block.contains("\"source = ? AND source_id = ?\""))
        assertTrue("renumber transaction must set seq", block.contains("put(\"seq\", newSeq)"))
        assertTrue("renumber must stay ONE transaction", block.contains("db.beginTransaction()"))
        assertTrue("marker written in the same transaction", block.contains("markMergedCallSeqFix(db)"))
        assertTrue("sqlite_sequence rewrite must be gone", !block.contains("sqlite_sequence"))
    }
}

