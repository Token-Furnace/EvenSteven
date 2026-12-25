package org.evensteven.phone.data

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #1321 renumber on a REAL SQLite table: the plan's UPDATE statements run
 * row-by-row in ONE transaction exactly as [UnifiedCallLogRepository] runs
 * them, both device shapes (S20 328 calls / 128 misplaced, S25 566 / 233).
 * `seq` is INTEGER PRIMARY KEY, so a plan that hands out numbers other rows
 * still have fails UNIQUE at the first such UPDATE - the defect this guards
 * against; the fix starts every new number above the highest seq ever used
 * (max of the table's MAX(seq) and sqlite_sequence).
 *
 * Host-JVM JDBC mirror of the shipped DDL string, not a retyped copy.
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
    // mirror of the repository's renumber transaction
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

    /**
     * One renumber publication: inserts the publication's new keys tail-first
     * exactly like the adapter (AUTOINCREMENT hands out their seqs), then
     * applies the plan's UPDATE statements row-by-row in ONE transaction.
     * Returns the executed plan; throws when an UPDATE collides (red on the
     * defect).
     */
    private fun renumber(encounter: List<Pair<MergedSeqKey, Long>>): Map<MergedSeqKey, Long> {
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
        val repair = MergedSeqOrdering.mergedCallSeqRepair(
            seqs,
            encounter,
            newKeyList.toSet(),
            highWater(),
        )
        updatesExecuted = 0
        if (repair.isEmpty()) return emptyMap()
        val conn = db()
        conn.autoCommit = false
        try {
            db().prepareStatement(renumberUpdate).use { up ->
                repair.forEach { (k, newSeq) ->
                    up.setLong(1, newSeq)
                    up.setString(2, k.source)
                    up.setString(3, k.sourceId)
                    up.executeUpdate()
                    updatesExecuted++
                }
            }
            conn.commit()
        } catch (t: Throwable) {
            runCatching { conn.rollback() }
            throw t
        } finally {
            conn.autoCommit = true
        }
        return repair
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

    // ------------------------------------------------------------------
    // S25 shape: 566 Android calls, misplaced block ids 88..320 (233 rows)
    // ------------------------------------------------------------------

    private fun s25Encounter(): List<Pair<MergedSeqKey, Long>> {
        val today = 1_770_000_000_000L
        val cellular = (1L..566L).map { id ->
            val wall = when {
                id in 88..320 -> 1_758_000_000_000L + id * 10_000L
                id >= 321 -> today + id * 1_000L
                else -> 1_500_000_000_000L + id
            }
            key("cellular", id) to wall
        }
        val sip = (1L..300L).map { id -> key("sip", id) to today + 500_000L + id * 1_000L }
        val textsEra = (1L..510L).map { id ->
            val source = if (id % 2 == 0L) "carrier" else "voip"
            val wall = if (id <= 500) 1_450_000_000_000L + id * 1_000_000L else today + id
            key(source, id) to wall
        }
        return (sip + textsEra + cellular).sortedByDescending { it.second }
    }

    @Test
    fun s25Shape566With233MisplacedRenumbersOnRealTable() {
        val encounter = s25Encounter()
        seed(wrongDb(encounter, 88L..320L, 10_000L))
        renumber(encounter)
        val after = readCallSeqs()
        assertEquals(encounter.map { it.first }.toSet().size, after.size)
        val shown = display(encounter, after)
        assertNewestFirst(shown)
        val cellular = shown.filter { it.first.source == "cellular" }
        val blockPos = cellular.mapIndexed { i, p -> i to p }
            .filter { it.second.first.sourceId.toLong() in 88..320 }.map { it.first }
        val newerPos = cellular.mapIndexed { i, p -> i to p }
            .filter { it.second.first.sourceId.toLong() >= 321 }.map { it.first }
        assertTrue("block below newer calls", blockPos.all { b -> newerPos.all { n -> n < b } })
    }

    // ------------------------------------------------------------------
    // S20 shape: 328 Android calls, 128 misplaced beyond the newest 200
    // ------------------------------------------------------------------

    private fun s20Encounter(): List<Pair<MergedSeqKey, Long>> {
        val today = 1_770_000_000_000L
        val cellular = (1L..328L).map { id ->
            val wall = if (id <= 128) 1_500_000_000_000L + id * 1_000_000L else today + id * 1_000L
            key("cellular", id) to wall
        }
        val sip = (1L..80L).map { id -> key("sip", id) to today + 400_000L + id * 1_000L }
        val textsEra = (1L..120L).map { id ->
            val source = if (id % 2 == 0L) "carrier" else "voip"
            key(source, id) to 1_450_000_000_000L + id * 1_000_000L
        }
        return (sip + textsEra + cellular).sortedByDescending { it.second }
    }

    @Test
    fun s20ShapeCapRaiseOldOnesComeLastOnRealTable() {
        val encounter = s20Encounter()
        val cellular = encounter.filter { it.first.source == "cellular" }
        val preKeys = cellular.sortedByDescending { it.second }.take(200).map { it.first }.toSet()
        val preEncounter = encounter.filter { it.first in preKeys || it.first.source != "cellular" }
        // First publication with the old cap: only the newest 200 Android calls.
        renumber(preEncounter)
        // Cap raised: the whole Android log is listed; the 128 older ones are
        // new keys inserted tail-first with the highest seqs so far.
        renumber(encounter)
        val after = readCallSeqs()
        val shown = display(encounter, after)
        assertNewestFirst(shown)
        val shownIds = shown.filter { it.first.source == "cellular" }.map { it.first.sourceId.toLong() }
        assertEquals((328L downTo 1L).toList(), shownIds)
    }

    @Test
    fun secondStartLeavesNoRepairAndNoWrites() {
        val encounter = s20Encounter()
        seed(wrongDb(encounter, 1L..128L, 40_000L))
        renumber(encounter)
        assertTrue("first start must renumber", updatesExecuted > 0)
        val before = dump()
        val seqBefore = sequenceDump()
        val second = renumber(encounter)
        assertTrue("second start must plan no repair", second.isEmpty())
        assertEquals(0, updatesExecuted)
        assertEquals(before, dump())
        assertEquals(seqBefore, sequenceDump())
    }

    @Test
    fun restoredOldCallWithNewIdLandsTopOfSourceBlockNotAboveNewerCalls() {
        val today = 1_770_000_000_000L
        val cellular = (1L..5L).map { id -> key("cellular", id) to today + id * 1_000L }
        val restoredKey = key("cellular", 900L)
        val restored = restoredKey to 1_500_000_000_000L // restored from backup: high _id, old date
        val sipKey = key("sip", 7L)
        val sip = sipKey to today + 10_000L // newer than every cellular call
        val encounter = listOf(sip, restored, cellular[4], cellular[3], cellular[2], cellular[1], cellular[0])
        // The restored call wrongly ranks above everything (tail-first at its first listing).
        val wrong = mutableMapOf<MergedSeqKey, Long>()
        encounter.forEachIndexed { i, p -> wrong[p.first] = 100L + i }
        seed(wrong)
        renumber(encounter)
        val after = readCallSeqs()
        val shown = display(encounter, after).map { it.first }
        // The newer SIP call stands above the restored one.
        assertTrue("newer call must stand above restored", shown.indexOf(sipKey) < shown.indexOf(restoredKey))
        // The restored old call jumps to the time of its source's newest call
        // and stands on top of its source block: above every older-wall cellular row.
        val cellularIds = shown.filter { it.source == "cellular" }.map { it.sourceId.toLong() }
        assertEquals(listOf(900L, 5L, 4L, 3L, 2L, 1L), cellularIds)
    }

    @Test
    fun newCallArrivingDuringRenumberKeepsTopPlace() {
        val today = 1_770_000_000_000L
        val encounter = listOf(
            key("cellular", 1L) to today + 1_000L,
            key("cellular", 2L) to today + 2_000L,
            key("sip", 3L) to today + 3_000L,
        )
        val wrong = mutableMapOf(
            key("cellular", 1L) to 500L,
            key("cellular", 2L) to 50L,
            key("sip", 3L) to 5L,
        )
        seed(wrong)
        val seqs = readCallSeqs()
        val repair = MergedSeqOrdering.mergedCallSeqRepair(seqs, encounter, emptySet(), highWater())
        assertTrue("broken table must renumber", repair.isNotEmpty())
        val conn = db()
        conn.autoCommit = false
        try {
            db().prepareStatement(renumberUpdate).use { up ->
                val entries = repair.entries.toList()
                entries.subList(0, 1).forEach { (k, newSeq) ->
                    up.setLong(1, newSeq); up.setString(2, k.source); up.setString(3, k.sourceId); up.executeUpdate()
                }
            }
            // The new call arrives while the renumber transaction is open.
            db().prepareStatement(
                "INSERT OR IGNORE INTO merged_call_seq (source, source_id) VALUES (?, ?)"
            ).use { ins ->
                ins.setString(1, "sip"); ins.setLong(2, 99L); ins.executeUpdate()
            }
            db().prepareStatement(renumberUpdate).use { up ->
                val entries = repair.entries.toList()
                entries.subList(1, entries.size).forEach { (k, newSeq) ->
                    up.setLong(1, newSeq); up.setString(2, k.source); up.setString(3, k.sourceId); up.executeUpdate()
                }
            }
            conn.commit()
        } catch (t: Throwable) {
            runCatching { conn.rollback() }
            throw t
        } finally {
            conn.autoCommit = true
        }
        val after = readCallSeqs()
        val newcomer = MergedSeqKey("sip", "99")
        val newcomerSeq = after.getValue(newcomer)
        repair.values.forEach { assertTrue("newcomer seq must top every renumbered row", newcomerSeq > it) }
        val full = encounter + (newcomer to today + 4_000L)
        val shown = display(full, after).map { it.first }
        assertEquals(newcomer, shown.first())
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
        // Fixed text only: no interpolation, no concatenation, no numbers or names.
        assertTrue(
            "log line must be the fixed message",
            block.contains("Log.w(TAG, \"merged call seq assignment failed; recents falls back to time order\")"),
        )
    }

    @Test
    fun repositoryStillRenumbersWithThisUpdateStatement() {
        val source = listOf(
            File("src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
            File("app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
        ).first { it.exists() }.readText()
        val block = source.substringAfter("if (repair.isNotEmpty())")
            .substringBefore("seqs = seqs + repair")
        assertTrue("renumber transaction must update by (source, source_id)", block.contains("\"source = ? AND source_id = ?\""))
        assertTrue("renumber transaction must set seq", block.contains("put(\"seq\", newSeq)"))
        assertTrue("renumber must stay ONE transaction", block.contains("db.beginTransaction()"))
        assertTrue("sqlite_sequence rewrite must be gone", !block.contains("sqlite_sequence"))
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
}
