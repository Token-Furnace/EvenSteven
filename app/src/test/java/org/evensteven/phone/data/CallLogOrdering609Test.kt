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
 * `UnifiedCallLogRepository` needs an Android runtime (its store is SQLCipher),
 * so this module's JVM tests cannot instantiate it: the live ORDER BY clauses
 * are read from the repository source (precedent:
 * CrossTransportCoordinatorOrderingTest) and executed against a JDBC sqlite
 * mirror of the real schema; the pins follow the code instead of a stale copy. Insertion key PRIMARY (sip `id` /
 * CallLog `_id`, both persisted at insert), wall display-only secondary:
 * a backward clock jump must not let wall-newest-cap drop just-arrived
 * older-stamped rows, and must not reorder Recents by wall.
 */
class CallLogOrdering609Test {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
        File("app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt")
    ).first { it.exists() }.readText()

    /** #1296: the cap both history sources read, pinned from the code, not a stale copy. */
    private val historyCap: Int by lazy {
        val m = Regex("RECENTS_HISTORY_CAP = (\\d+)").find(source)
        checkNotNull(m) { "RECENTS_HISTORY_CAP constant missing" }
        m.groupValues[1].toInt()
    }

    /** Live `ORDER BY` clause of the sip_call_logs read, e.g. `id DESC, timestamp_ms DESC`. */
    private val sipOrderBy: String by lazy {
        val marker = "FROM sip_call_logs ORDER BY "
        assertTrue("sip read must ORDER BY", source.contains(marker))
        val clause = source.substringAfter(marker).substringBefore(" LIMIT ").trim()
        assertTrue("sip read must keep its LIMIT right after ORDER BY", !clause.contains("LIMIT"))
        assertTrue("sip read must cap at RECENTS_HISTORY_CAP", source.contains("LIMIT \$RECENTS_HISTORY_CAP"))
        clause
    }

    /** Live sortOrder of the system CallLog read, translated to mirror column names. */
    private val systemOrderBy: String by lazy {
        val raw = Regex("\"([^\"\\n]*CallLog\\.Calls\\.(?:DATE|_ID)[^\"\\n]*DESC[^\"\\n]*)\"")
            .find(source)?.groupValues?.get(1)
            ?: error("system CallLog query must order by DATE/_ID DESC")
        assertTrue("count<RECENTS_HISTORY_CAP cap must stay", source.contains("count < RECENTS_HISTORY_CAP"))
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
            // Real v1 schema from the encrypted store (no migration map: #851
            // no-backcompat starts empty); the mirror table is the shipped schema.
            stmt.execute(CallHistorySchema.MERGED_CALL_SEQ)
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
            stmt.executeQuery("SELECT id FROM sip_call_logs ORDER BY $sipOrderBy LIMIT $historyCap").use { rs ->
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

    /** Runs the repository's live system sortOrder with the count<RECENTS_HISTORY_CAP cap on the mirror. */
    private fun systemCap(): List<Long> =
        db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT _id FROM calls ORDER BY $systemOrderBy LIMIT $historyCap").use { rs ->
                buildList { while (rs.next()) add(rs.getLong(1)) }
            }
        }

    private fun descending(from: Long, to: Long): List<Long> =
        (to..from).reversed().toList()

    private fun burst(size: Int, ts: Long): LongArray = LongArray(size) { ts }

    @Test
    fun sipInMemorySortKeepsInsertionPrimaryBeforeWall() {
        // The SIP-local sort comparator cannot run without the Android
        // repository, so its key order is pinned in source: localDbId (insertion)
        // must sort before the wall timestampMs field.
        val block = source.substringAfter("val sipLogs = readLocalSipLogs()")
            .substringBefore("?.let { withBlockReasons")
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
        insertSip(burst(historyCap, 1000L))
        // Clock steps backward before these five arrive: they are stamped older
        // than every row above although they arrived last.
        insertSip(burst(5, 900L))
        val kept = sipCap()
        assertEquals(historyCap, kept.size)
        // Arrival-newest cap = ids 6..cap+5; the just-arrived last five must survive.
        assertEquals(descending((historyCap + 5).toLong(), 6L), kept)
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
        insertSip(burst(historyCap, 1000L))
        insertSip(burst(5, 900L)) // backward burst, arrived last
        val kept = sipCap()
        assertEquals(historyCap, kept.size)
        // Arrival-newest cap = ids 7..cap+6: junk id 1 is the oldest arrival and
        // drops first, the just-arrived last five survive; wall-newest would
        // keep the far-future junk and drop the whole backward burst.
        assertEquals(descending((historyCap + 6).toLong(), 7L), kept)
    }

    // ------------------------------------------------------------------
    // system CallLog _ID cap (S8)
    // ------------------------------------------------------------------

    @Test
    fun systemBackwardJumpCapKeepsJustArrivedOlderDatedRows() {
        insertCalls(burst(historyCap, 1000L))
        insertCalls(burst(5, 900L))
        val kept = systemCap()
        assertEquals(historyCap, kept.size)
        assertEquals(descending((historyCap + 5).toLong(), 6L), kept)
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
        insertCalls(burst(historyCap, 1000L))
        insertCalls(burst(5, 900L))
        val kept = systemCap()
        assertEquals(historyCap, kept.size)
        assertEquals(descending((historyCap + 6).toLong(), 7L), kept)
    }

    // ------------------------------------------------------------------
    // Merged cross-stream sort (#609 follow-up): persisted unified seq
    // ------------------------------------------------------------------

    /** Reads the mirror merged_call_seq table exactly as the adapter does. */
    private fun readCallSeqs(): Map<MergedSeqKey, Long> =
        db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT source, source_id, seq FROM merged_call_seq").use { rs ->
                buildMap { while (rs.next()) put(MergedSeqKey(rs.getString(1), rs.getString(2)), rs.getLong(3)) }
            }
        }

    /**
     * One simulated refresh publication: inserts newly seen
     * (source, source_id) pairs in the pure assign order (AUTOINCREMENT
     * hands out `seq`), reads the map back, and returns the merged order
     * from the real :data sort. [encounter] is (key, wallMs) in encounter
     * order (SIP block first, then cellular, each newest-first).
     */
    private fun refreshMerged(encounter: List<Pair<MergedSeqKey, Long>>): List<MergedSeqKey> {
        val newKeys = MergedSeqOrdering.newKeysInAssignOrder(
            readCallSeqs().keys, encounter.map { it.first },
        )
        db().prepareStatement(
            "INSERT OR IGNORE INTO merged_call_seq (source, source_id) VALUES (?, ?)"
        ).use { insert ->
            newKeys.forEach { key ->
                insert.setString(1, key.source)
                insert.setLong(2, key.sourceId.toLong())
                insert.executeUpdate()
            }
        }
        return MergedSeqOrdering.sortByMergedSeq(
            encounter, readCallSeqs(), { it.first }, { it.second },
        ).map { it.first }
    }

    private fun key(source: String, id: Long) = MergedSeqKey(source, id.toString())

    @Test
    fun mergedBackwardJumpAcrossStreamsKeepsArrivalOrder() {
        // SIP call at wall 1000 seeds; clock jumps back; a cellular call
        // stamped 900 arrives next, then a SIP call stamped 800. Merged
        // order must be arrival order at every publication.
        assertEquals(
            listOf(key("sip", 1)),
            refreshMerged(listOf(key("sip", 1) to 1000L)),
        )
        assertEquals(
            listOf(key("cellular", 7), key("sip", 1)),
            refreshMerged(listOf(key("sip", 1) to 1000L, key("cellular", 7) to 900L)),
        )
        assertEquals(
            listOf(key("sip", 2), key("cellular", 7), key("sip", 1)),
            refreshMerged(
                listOf(key("sip", 2) to 800L, key("sip", 1) to 1000L, key("cellular", 7) to 900L)
            ),
        )
    }

    @Test
    fun mergedForwardJumpDoesNotFutureDateReorder() {
        // Far-future-stamped SIP row seeds first; a later cellular row
        // stamped 100 must still merge above it.
        refreshMerged(listOf(key("sip", 1) to 999999L))
        assertEquals(
            listOf(key("cellular", 3), key("sip", 1)),
            refreshMerged(listOf(key("sip", 1) to 999999L, key("cellular", 3) to 100L)),
        )
    }

    @Test
    fun mergedSeqIsStableAcrossRefreshes() {
        refreshMerged(listOf(key("sip", 1) to 1000L, key("cellular", 2) to 900L))
        val before = readCallSeqs()
        refreshMerged(
            listOf(key("sip", 3) to 1100L, key("sip", 1) to 1000L, key("cellular", 2) to 900L)
        )
        val after = readCallSeqs()
        before.forEach { (k, seq) -> assertEquals(seq, after.getValue(k)) }
    }

    @Test
    fun mergedCallSortIsSeqPrimaryInRepositorySource() {
        // The wall-primary cross-stream sort is gone; publication assigns
        // seqs and sorts by them on the v5 schema (steps 3 and 4).
        assertTrue(source.contains("assignMergedCallSeqs(encounter)"))
        assertTrue(source.contains("sortMergedCallRecords(encounter, seqs)"))
        assertTrue(!source.contains(".sortedByDescending { it.timestampMs }"))
        assertTrue(source.contains("merged_call_seq"))
        // #851 no-backcompat: the migration map and its version pin are gone;
        // the encrypted store starts empty at v1 (CallHistoryStore).
        assertTrue(!source.contains("CALL_LOG_MIGRATIONS"))
        assertTrue(!source.contains("DB_VERSION"))
        assertTrue(CallHistorySchema.MERGED_CALL_SEQ.contains("seq INTEGER PRIMARY KEY AUTOINCREMENT"))
    }

    @Test
    fun mergedConversationSortIsSeqPrimaryInUiAndVoipSources() {
        val mainSource = listOf(
            File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
            File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
        ).first { it.exists() }.readText()
        assertTrue(mainSource.contains("sortMergedConversations("))
        assertTrue(mainSource.contains("assignMergedConversationSeqs(encounterKeys)"))
        assertTrue(!mainSource.contains(".sortedByDescending { it.lastTimestampMs }"))

        val voipSource = File(
            listOf(
                File("src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt"),
                File("app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt"),
            ).first { it.exists() }.absolutePath
        ).readText()
        val voipDaoSource = File(
            listOf(
                File("../eventlog/src/main/kotlin/org/evensteven/phone/eventlog/messages/VoipMessageDao.kt"),
                File("eventlog/src/main/kotlin/org/evensteven/phone/eventlog/messages/VoipMessageDao.kt"),
            ).first { it.exists() }.absolutePath
        ).readText()
        val voipSeqEntitySource = File(
            listOf(
                File("../eventlog/src/main/kotlin/org/evensteven/phone/eventlog/messages/ConversationSeqRow.kt"),
                File("eventlog/src/main/kotlin/org/evensteven/phone/eventlog/messages/ConversationSeqRow.kt"),
            ).first { it.exists() }.absolutePath
        ).readText()
        // Storage pin: the VoIP store moved onto the encrypted Room foundation
        // (#851 Store B). The merged-order logic and the #609 rowid ordering
        // are still the source of truth, now expressed as DAO SQL.
        assertTrue(voipSource.contains("assignMergedConversationSeqs("))
        assertTrue(voipSource.contains("MergedSeqOrdering.newKeysInAssignOrder"))
        assertTrue(voipDaoSource.contains("merged_conv_seq"))
        assertTrue(voipSeqEntitySource.contains("@PrimaryKey(autoGenerate = true)"))
        assertTrue(voipSeqEntitySource.contains("unique = true"))
        // Last-message identity is the latest inserted row, not wall-newest.
        assertTrue(voipDaoSource.contains("MAX(rowid) AS max_rowid"))
        assertTrue(voipDaoSource.contains("ORDER BY m.rowid DESC"))
        // Display order is insertion order; wall time never reorders.
        assertTrue(voipDaoSource.contains("ORDER BY rowid DESC LIMIT :limit"))
    }
}
