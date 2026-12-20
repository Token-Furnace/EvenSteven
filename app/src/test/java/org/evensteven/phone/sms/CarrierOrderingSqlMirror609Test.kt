package org.evensteven.phone.sms

import java.sql.Connection
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #609 follow-up SQL-seam mirror (sqlite-jdbc): the provider-read caps must
 * select by insertion order PRIMARY (_id DESC), wall date display-only, so a
 * clock jump cannot drop a just-arrived row stamped older from history or the
 * retry window. Clauses mirror ProofCarrierSmsHistorySupport (SMS reader),
 * MmsLive.rows (LIMIT 40) and MmsLive.retryPending (LIMIT 50); the pre-fix
 * wall-primary clauses run as negative controls inside each case and must
 * violate the pin (semantic red against old wall SQL).
 */
class CarrierOrderingSqlMirror609Test {

    private fun keptIds(conn: Connection, clause: String): List<Long> =
        conn.createStatement().use { st ->
            val rs = st.executeQuery("SELECT _id FROM t $clause")
            buildList { while (rs.next()) add(rs.getLong(1)) }
        }

    private fun seed(conn: Connection, rows: List<Pair<Long, Long>>) {
        conn.createStatement().use { st ->
            rows.forEach { (id, date) ->
                st.execute("INSERT INTO t (_id, date, m_type) VALUES ($id, $date, 130)")
            }
        }
    }

    @Test
    fun smsReaderCapKeepsJustArrivedRowStampedOlder() {
        // 500 rows inserted ids 1..500 wall 10*i; the clock jumps backward
        // before row 501 arrives stamped 5, older than every earlier row.
        val newClause = "ORDER BY _id DESC LIMIT 500"
        val oldClause = "ORDER BY date DESC, _id DESC LIMIT 500"
        val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
        try {
            conn.createStatement().use { it.execute("CREATE TABLE t (_id INTEGER PRIMARY KEY AUTOINCREMENT, date INTEGER, m_type INTEGER)") }
            seed(conn, (1..500).map { i -> i.toLong() to (10L * i) } + (501L to 5L))
            val kept = keptIds(conn, newClause)
            assertEquals(500, kept.size)
            assertTrue("just-arrived row 501 stamped older must stay in history", kept.contains(501L))
            assertTrue("oldest-inserted row 1 dropped by the cap", !kept.contains(1L))
            // negative control: the pre-fix wall clause drops the just-arrived row.
            val oldKept = keptIds(conn, oldClause)
            assertEquals(500, oldKept.size)
            assertTrue("pre-fix wall clause must drop row 501 (semantic red)", !oldKept.contains(501L))
        } finally {
            conn.close()
        }
    }

    @Test
    fun mmsRowsCapKeepsJustArrivedRowStampedOlder() {
        val newClause = "WHERE m_type IN (128,130,132) ORDER BY _id DESC LIMIT 40"
        val oldClause = "WHERE m_type IN (128,130,132) ORDER BY date DESC, _id DESC LIMIT 40"
        val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
        try {
            conn.createStatement().use { it.execute("CREATE TABLE t (_id INTEGER PRIMARY KEY AUTOINCREMENT, date INTEGER, m_type INTEGER)") }
            seed(conn, (1..40).map { i -> i.toLong() to (10L * i) } + (41L to 5L))
            val kept = keptIds(conn, newClause)
            assertEquals(40, kept.size)
            assertTrue(kept.contains(41L))
            assertTrue(!kept.contains(1L))
            val oldKept = keptIds(conn, oldClause)
            assertEquals(40, oldKept.size)
            assertTrue("pre-fix wall clause must drop row 41", !oldKept.contains(41L))
        } finally {
            conn.close()
        }
    }

    @Test
    fun retryPendingCapKeepsJustArrivedPendingStampedOlder() {
        val newClause = "WHERE m_type=130 ORDER BY _id DESC LIMIT 50"
        val oldClause = "WHERE m_type=130 ORDER BY date DESC, _id DESC LIMIT 50"
        val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
        try {
            conn.createStatement().use { it.execute("CREATE TABLE t (_id INTEGER PRIMARY KEY AUTOINCREMENT, date INTEGER, m_type INTEGER)") }
            seed(conn, (1..50).map { i -> i.toLong() to (10L * i) } + (51L to 5L))
            val kept = keptIds(conn, newClause)
            assertEquals(50, kept.size)
            assertTrue(kept.contains(51L))
            assertTrue(!kept.contains(1L))
            val oldKept = keptIds(conn, oldClause)
            assertEquals(50, oldKept.size)
            assertTrue("pre-fix wall clause must drop row 51", !oldKept.contains(51L))
        } finally {
            conn.close()
        }
    }
}
