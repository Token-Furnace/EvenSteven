package org.evensteven.phone.sms.eligibility

import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Test

/** Runs the live clause against Android's pdu column names: a wrong name fails here, not silently on the phone. */
class KnownAnnouncementSqlTest {

    private fun known(tid: String, loc: String, sub: Int, vararg rows: String): Int =
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { st ->
                st.execute("CREATE TABLE pdu (_id INTEGER PRIMARY KEY, m_type INTEGER, tr_id TEXT, ct_l TEXT, sub_id INTEGER, resp_st INTEGER)")
                rows.forEach { st.execute("INSERT INTO pdu (m_type, tr_id, ct_l, sub_id, resp_st) VALUES ($it)") }
            }
            db.prepareStatement("SELECT COUNT(*) FROM pdu WHERE ${MmsRules.KNOWN_ANNOUNCEMENT}").use { q ->
                q.setString(1, tid); q.setString(2, loc); q.setString(3, sub.toString()); q.setString(4, loc)
                q.executeQuery().use { it.next(); it.getInt(1) }
            }
        }

    @Test fun repeatOfAWaitingOrStoredMessageIsKnown() {
        assertEquals(1, known("T1", "http://m/1", 1, "130, 'T1', 'http://m/1', 1, NULL"))
        assertEquals(1, known("T1", "http://m/1", 1, "132, 'T1', 'http://m/1', 1, NULL"))
        assertEquals("failed download", 1, known("T1", "http://m/1", 1, "130, 'T1', 'http://m/1', 1, -1"))
        assertEquals("new transaction id, same place", 1, known("T2", "http://m/1", 1, "132, 'T1', 'http://m/1', 1, NULL"))
        assertEquals("marked unavailable", 1, known("T1", "http://m/2", 1, "130, 'T1', 'http://m/1', 1, -2"))
    }

    @Test fun newMessagesStayNew() {
        assertEquals("another message", 0, known("T2", "http://m/2", 1, "132, 'T1', 'http://m/1', 1, NULL"))
        assertEquals("reused id, new place", 0, known("T1", "http://m/2", 1, "132, 'T1', 'http://m/1', 1, NULL"))
        assertEquals("same place, other SIM and id", 0, known("T2", "http://m/1", 2, "132, 'T1', 'http://m/1', 1, NULL"))
        assertEquals("a sent message", 0, known("T1", "http://m/1", 1, "128, 'T1', 'http://m/1', 1, NULL"))
    }
}
