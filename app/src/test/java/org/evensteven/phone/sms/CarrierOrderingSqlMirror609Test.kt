package org.evensteven.phone.sms

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #609 follow-up SQL-seam mirror (sqlite-jdbc): the provider reads select by
 * insertion order PRIMARY (_id DESC), wall date display-only, so a clock jump
 * cannot drop or reorder a just-arrived row stamped older in history or the
 * retry window; the history readers load every row since #1110, the retry
 * window keeps its LIMIT-50 cap.
 *
 * The mirror clauses are SOURCE-PINNED (precedent: CrossTransportCoordinator
 * OrderingTest / CallLogOrdering609Test): the live ORDER BY / selection
 * strings are read from ProofCarrierSmsHistorySupport (SMS reader),
 * MmsLive.rows (uncapped _id DESC since #1110) and MmsLive.retryPending
 * (LIMIT 50) and executed against a JDBC sqlite mirror, so the pins follow
 * the producer code instead of a stale copy. Reverting any producer ORDER BY
 * to wall-primary changes the live clause and these clock-jump pins go red;
 * no hardcoded mirror SQL clause is asserted anywhere.
 */
class CarrierOrderingSqlMirror609Test {

    private val smsSupportSource: String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/ProofCarrierSmsHistorySupport.kt"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/ProofCarrierSmsHistorySupport.kt"),
    ).first { it.exists() }.readText()

    private val mmsSource: String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/MmsLive.kt"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/MmsLive.kt"),
    ).first { it.exists() }.readText()

    private val rulesSource: String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/MmsRules.kt"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/MmsRules.kt"),
    ).first { it.exists() }.readText()

    /** Live sortOrder of the SMS reader history read, Telephony.Sms columns mapped to mirror names. */
    private val smsReaderSort: String by lazy {
        val section = smsSupportSource
            .substringAfter("Telephony.Sms.CONTENT_URI,\n                projection,")
            .substringBefore(")?.use { cursor ->")
        val raw = Regex("\"([^\"\\n]*DESC[^\"\\n]*)\"").find(section)?.groupValues?.get(1)
            ?: error("SMS reader query must ORDER BY DESC inside the CONTENT_URI read")
        assertTrue("SMS reader sort must stay query-side LIMIT-free (whole-store load, #1110)", !raw.contains("LIMIT"))
        raw.replace(Regex("\\$\\{Telephony\\.Sms\\.(\\w+)\\}")) { m -> m.groupValues[1].lowercase() }
    }

    /** Live MAX_ROWS const of the SMS reader (pin reads it; seed size below). */
    private val smsMaxRows: Int by lazy {
        Regex("const val MAX_ROWS = (\\d+)").find(smsSupportSource)?.groupValues?.get(1)?.toInt()
            ?: error("SMS reader MAX_ROWS cap const missing")
    }

    /**
     * Live (selection, sortOrder) of the MmsLive queries: rows uncapped
     * (_id DESC, #1110), retryPending LIMIT 50 and ownNumbers LIMIT 40.
     * Kotlin templates in the selection get the live constant, or SIM 1 for
     * the subscription.
     */
    private val mmsCappedQueries: List<Pair<String, String>> by lazy {
        val literal = Regex("query\\(MMS,\\s*arrayOf\\([^)]*\\)\\s*,\\s*\"([^\"]*)\"\\s*,\\s*null\\s*,\\s*\"([^\"]*)\"")
            .findAll(mmsSource).map { it.groupValues[1] to it.groupValues[2] }
            .filter { it.second.contains("LIMIT") }
            .map { (selection, sort) ->
                selection.replace("\${MmsRules.INCOMPLETE}", incompletePrefix).replace("\$sub", "1") to sort
            }.toList()
        // rows() (#1110) is uncapped: its literal pair is the shared `base`
        // selection + uncapped "_id DESC" sort (the old newest-40 default and
        // include-ids backfill are gone); pin that pair the same way,
        // following the producer code.
        val rowsSection = mmsSource.substringAfter("fun rows(")
        val base = Regex("val base = \"([^\"]+)\"").find(rowsSection)?.groupValues?.get(1)
            ?: error("MmsLive rows() must keep its literal base selection")
        val rowsSort = Regex("\"(_id DESC[^\"]*)\"").find(rowsSection)?.groupValues?.get(1)
            ?: error("MmsLive rows() must keep its literal uncapped _id DESC sort (#1110)")
        val rowsQuery = base.replace("\${MmsRules.INCOMPLETE}", incompletePrefix) to rowsSort
        (literal + rowsQuery).also {
            assertEquals("MmsLive rows/retryPending/ownNumbers reader queries", 3, it.size)
        }
    }

    /** Live marker in ct_l of a received row that is still being written. */
    private val incompletePrefix: String by lazy {
        Regex("const val INCOMPLETE = \"([^\"]+)\"").find(rulesSource)?.groupValues?.get(1)
            ?: error("MmsRules.INCOMPLETE const missing")
    }

    private fun limitOf(sortOrder: String): Int =
        Regex("LIMIT (\\d+)").find(sortOrder)?.groupValues?.get(1)?.toInt()
            ?: error("capped MmsLive query must keep its LIMIT inside the sortOrder")

    private fun keptIds(conn: Connection, tail: String): List<Long> =
        conn.createStatement().use { st ->
            val rs = st.executeQuery("SELECT _id FROM t $tail")
            buildList { while (rs.next()) add(rs.getLong(1)) }
        }

    private fun createMmsTable(conn: Connection) {
        conn.createStatement().use {
            it.execute("CREATE TABLE t (_id INTEGER PRIMARY KEY AUTOINCREMENT, date INTEGER, m_type INTEGER, msg_box INTEGER DEFAULT 1, sub_id INTEGER DEFAULT 1, ct_l TEXT)")
        }
    }

    private fun seed(conn: Connection, rows: List<Pair<Long, Long>>) {
        conn.createStatement().use { st ->
            rows.forEach { (id, date) ->
                st.execute("INSERT INTO t (_id, date, m_type) VALUES ($id, $date, 130)")
            }
        }
    }

    private fun descending(from: Long, to: Long): List<Long> = (to..from).reversed().toList()

    @Test
    fun smsReaderLoadKeepsJustArrivedRowStampedOlder() {
        // #1110: the history load reads every row (no MAX_ROWS cap anymore), so
        // the just-arrived row stamped older stays in history together with the
        // oldest-inserted row; _id DESC primary keeps arrival-newest first under
        // clock jumps (wall date display-only).
        val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
        try {
            conn.createStatement().use { it.execute("CREATE TABLE t (_id INTEGER PRIMARY KEY AUTOINCREMENT, date INTEGER, m_type INTEGER)") }
            seed(conn, (1..smsMaxRows).map { i -> i.toLong() to (10L * i) } + (smsMaxRows + 1L to 5L))
            val kept = keptIds(conn, "ORDER BY $smsReaderSort")
            assertEquals(smsMaxRows + 1, kept.size)
            assertEquals(descending(smsMaxRows + 1L, 1L), kept)
            assertTrue("just-arrived row ${smsMaxRows + 1} stamped older must stay in history", kept.contains(smsMaxRows + 1L))
            assertTrue("oldest-inserted row 1 must stay too (cap lifted)", kept.contains(1L))
        } finally {
            conn.close()
        }
    }

    @Test
    fun mmsRowsLoadKeepsJustArrivedRowStampedOlder() {
        val (selection, sortOrder) = mmsCappedQueries.single { it.first.contains("128") }
        val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
        try {
            createMmsTable(conn)
            seed(conn, (1..40).map { i -> i.toLong() to (10L * i) } + (41L to 5L))
            // #1110: rows() loads every row, no LIMIT-40 cap — the just-arrived
            // row stamped older stays, and the oldest-inserted row stays too.
            val kept = keptIds(conn, "WHERE $selection ORDER BY $sortOrder")
            assertEquals(41, kept.size)
            assertEquals(descending(41L, 1L), kept)
            assertTrue(kept.contains(41L))
            assertTrue(kept.contains(1L))
            // A row still being written is hidden; one with a plain location is not.
            conn.createStatement().use {
                it.execute("UPDATE t SET ct_l='${incompletePrefix}http://mmsc/a' WHERE _id=41")
                it.execute("UPDATE t SET ct_l='http://mmsc/b' WHERE _id=40")
            }
            assertEquals(descending(40L, 1L), keptIds(conn, "WHERE $selection ORDER BY $sortOrder"))
        } finally {
            conn.close()
        }
    }

    @Test
    fun retryPendingCapKeepsJustArrivedPendingStampedOlder() {
        val (selection, sortOrder) = mmsCappedQueries.single { it.first == "m_type=130" }
        val limit = limitOf(sortOrder)
        val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
        try {
            createMmsTable(conn)
            seed(conn, (1..limit).map { i -> i.toLong() to (10L * i) } + (limit + 1L to 5L))
            val kept = keptIds(conn, "WHERE $selection ORDER BY $sortOrder")
            assertEquals(limit, kept.size)
            assertEquals(descending(limit + 1L, 2L), kept)
            assertTrue(kept.contains(limit + 1L))
            assertTrue(!kept.contains(1L))
        } finally {
            conn.close()
        }
    }

    @Test
    fun ownNumberCapKeepsJustArrivedRowStampedOlder() {
        val (selection, sortOrder) = mmsCappedQueries.single { it.first.contains("m_type=132") }
        val limit = limitOf(sortOrder)
        val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
        try {
            createMmsTable(conn)
            seed(conn, (1..limit).map { i -> i.toLong() to (10L * i) } + (limit + 1L to 5L))
            conn.createStatement().use { it.execute("UPDATE t SET m_type=132") }
            assertEquals(descending(limit + 1L, 2L), keptIds(conn, "WHERE $selection ORDER BY $sortOrder"))
        } finally {
            conn.close()
        }
    }
}
