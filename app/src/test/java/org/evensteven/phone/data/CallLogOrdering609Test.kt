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
 * #609 follow-up clock-jump verifier for the call-log ordering surfaces:
 * sip_call_logs SQL cap (S7) and the system CallLog _ID cap (S8).
 *
 * `UnifiedCallLogRepository` is an Android SQLiteOpenHelper this module's JVM
 * tests cannot instantiate, so the live ORDER BY clauses are read from the
 * repository source (precedent: CrossTransportCoordinatorOrderingTest) and
 * executed against a JDBC sqlite mirror of the real schema; the pins follow
 * the code instead of a stale copy. Insertion key PRIMARY (sip `id` /
 * CallLog `_id`, both persisted at insert), wall display-only secondary:
 * a backward clock jump must not let wall-newest-200 drop just-arrived
 * older-stamped rows, and must not reorder Recents by wall.
 */
class CallLogOrdering609Test {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
        File("app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt")
    ).first { it.exists() }.readText()

    /** Live `ORDER BY` clause of the sip_call_logs read, e.g. `id DESC, timestamp_ms DESC`. */
    private val sipOrderBy: String by lazy {
        val marker = "FROM sip_call_logs ORDER BY "
        assertTrue("sip read must ORDER BY", source.contains(marker))
        val clause = source.substringAfter(marker).substringBefore(" LIMIT 200").trim()
        assertTrue("sip read must keep LIMIT 200 right after ORDER BY", !clause.contains("LIMIT"))
        clause
    }

    /** Live sortOrder of the system CallLog read, translated to mirror column names. */
    private val systemOrderBy: String by lazy {
        val raw = Regex("\"([^\"\\n]*CallLog\\.Calls\\.(?:DATE|_ID)[^\"\\n]*DESC[^\"\\n]*)\"")
            .find(source)?.groupValues?.get(1)
            ?: error("system CallLog query must order by DATE/_ID DESC")
        assertTrue("count<200 cap must stay", source.contains("count < 200"))
        raw.replace("\${CallLog.Calls.DATE}", "date").replace("\${CallLog.Calls._ID}", "_id")
    }

    private var path: Path? = null
    private var connection: Connection? = null

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        path = Files.createTempFile("calllog-order-609", ".db")
        connection = DriverManager.getConnection("jdbc:sqlite:${path!!}")
        connection!!.createStatement().use { stmt ->
            stmt.execute(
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
            stmt.execute(
                """
                CREATE TABLE calls (
                    _id INTEGER PRIMARY KEY AUTOINCREMENT,
                    date INTEGER NOT NULL,
                    number TEXT NOT NULL DEFAULT ''
                )
                """.trimIndent()
            )
        }
    }

    @After
    fun tearDown() {
        runCatching { connection?.close() }
        connection = null
        path?.let { runCatching { Files.deleteIfExists(it) } }
    }

    private fun db(): Connection = checkNotNull(connection)

    /** Inserts SIP rows in encounter order, one per [ts] entry, ids assigned by insert. */
    private fun insertSip(ts: LongArray) {
        db().createStatement().use { stmt ->
            ts.forEach { t ->
                stmt.execute(
                    "INSERT INTO sip_call_logs (remote_number, remote_name, account_id," +
                        " account_label, direction, timestamp_ms, duration_sec) VALUES" +
                        " ('+15550100', 'R', 'acct', 'PBX', 'INCOMING', $t, 0)"
                )
            }
        }
    }

    /** Runs the repository's live sip query (cap included) on the mirror. */
    private fun sipCap(): List<Long> =
        db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT id FROM sip_call_logs ORDER BY $sipOrderBy LIMIT 200").use { rs ->
                buildList { while (rs.next()) add(rs.getLong(1)) }
            }
        }

    /** Inserts system rows in encounter order, one per [date] entry. */
    private fun insertCalls(date: LongArray) {
        db().createStatement().use { stmt ->
            date.forEach { d ->
                stmt.execute("INSERT INTO calls (date) VALUES ($d)")
            }
        }
    }

    /** Runs the repository's live system sortOrder with the count<200 cap on the mirror. */
    private fun systemCap(): List<Long> =
        db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT _id FROM calls ORDER BY $systemOrderBy LIMIT 200").use { rs ->
                buildList { while (rs.next()) add(rs.getLong(1)) }
            }
        }

    private fun descending(from: Long, to: Long): List<Long> =
        (to..from).reversed().toList()

    private fun burst(size: Int, ts: Long): LongArray = LongArray(size) { ts }

    @Test
    fun sipInMemorySortKeepsInsertionPrimaryBeforeWall() {
        // The SIP-local take(300) comparator cannot run without the Android
        // repository, so its key order is pinned in source: localDbId (insertion)
        // must sort before the wall timestampMs field.
        val block = source.substringAfter("val sipLogs = readLocalSipLogs()")
            .substringBefore("?.take(300)")
        val localDbIdAt = block.indexOf("localDbId")
        val wallAt = block.indexOf("timestampMs")
        assertTrue("sip comparator block missing", localDbIdAt >= 0 && wallAt >= 0)
        assertTrue(
            "sip in-memory sort must order localDbId (insertion) PRIMARY before wall timestampMs",
            localDbIdAt < wallAt
        )
    }

    // ------------------------------------------------------------------
    // sip_call_logs SQL cap (S7)
    // ------------------------------------------------------------------

    @Test
    fun sipBackwardJumpCapKeepsJustArrivedOlderStampedRows() {
        insertSip(burst(200, 1000L))
        // Clock steps backward before these five arrive: they are stamped older
        // than every row above although they arrived last.
        insertSip(burst(5, 900L))
        val kept = sipCap()
        assertEquals(200, kept.size)
        // Arrival-newest 200 = ids 6..205; the just-arrived 201..205 must survive.
        assertEquals(descending(205L, 6L), kept)
    }

    @Test
    fun sipBackwardJumpOrdersNewestInsertedFirstNotWall() {
        insertSip(longArrayOf(1000L))
        insertSip(longArrayOf(800L)) // backward jump between the two calls
        assertEquals(listOf(2L, 1L), sipCap())
    }

    @Test
    fun sipForwardJumpKeepsNewestInsertedFirst() {
        insertSip(longArrayOf(100L))
        insertSip(longArrayOf(900L)) // forward jump between the two calls
        assertEquals(listOf(2L, 1L), sipCap())
    }

    @Test
    fun sipEqualWallTiesOrderNewestInsertedFirst() {
        insertSip(longArrayOf(500L, 500L))
        assertEquals(listOf(2L, 1L), sipCap())
    }

    @Test
    fun sipFarFutureJunkCannotCrowdOutArrivalsInsideCap() {
        insertSip(longArrayOf(999999L)) // junk stamped far future, inserted first
        insertSip(burst(200, 1000L))
        insertSip(burst(5, 900L)) // backward burst, arrived last
        val kept = sipCap()
        assertEquals(200, kept.size)
        // Arrival-newest 200 = ids 7..206: junk id 1 is the oldest arrival and
        // drops first, the just-arrived 202..206 survive; wall-newest would
        // keep the far-future junk and drop the whole backward burst.
        assertEquals(descending(206L, 7L), kept)
    }

    // ------------------------------------------------------------------
    // system CallLog _ID cap (S8)
    // ------------------------------------------------------------------

    @Test
    fun systemBackwardJumpCapKeepsJustArrivedOlderDatedRows() {
        insertCalls(burst(200, 1000L))
        insertCalls(burst(5, 900L))
        val kept = systemCap()
        assertEquals(200, kept.size)
        assertEquals(descending(205L, 6L), kept)
    }

    @Test
    fun systemBackwardJumpOrdersNewestInsertedFirstNotWall() {
        insertCalls(longArrayOf(1000L))
        insertCalls(longArrayOf(800L))
        assertEquals(listOf(2L, 1L), systemCap())
    }

    @Test
    fun systemForwardJumpKeepsNewestInsertedFirst() {
        insertCalls(longArrayOf(100L))
        insertCalls(longArrayOf(900L))
        assertEquals(listOf(2L, 1L), systemCap())
    }

    @Test
    fun systemEqualWallTiesOrderNewestInsertedFirst() {
        insertCalls(longArrayOf(500L, 500L))
        assertEquals(listOf(2L, 1L), systemCap())
    }

    @Test
    fun systemFarFutureJunkCannotCrowdOutArrivalsInsideCap() {
        insertCalls(longArrayOf(999999L))
        insertCalls(burst(200, 1000L))
        insertCalls(burst(5, 900L))
        val kept = systemCap()
        assertEquals(200, kept.size)
        assertEquals(descending(206L, 7L), kept)
    }
}
