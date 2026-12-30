package org.evensteven.phone.sms.eligibility

import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Test

/** Runs the live clause against Android's pdu column names: a wrong name fails here, not silently on the phone. */
class KnownAnnouncementSqlTest {

    private fun known(loc: String, sub: Int, vararg rows: String): Int =
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { st ->
                st.execute("CREATE TABLE pdu (_id INTEGER PRIMARY KEY, m_type INTEGER, tr_id TEXT, ct_l TEXT, sub_id INTEGER, resp_st INTEGER)")
                rows.forEach { st.execute("INSERT INTO pdu (m_type, tr_id, ct_l, sub_id, resp_st) VALUES ($it)") }
            }
            db.prepareStatement("SELECT COUNT(*) FROM pdu WHERE ${MmsRules.KNOWN_ANNOUNCEMENT}").use { q ->
                q.setString(1, sub.toString()); q.setString(2, loc)
                q.executeQuery().use { it.next(); it.getInt(1) }
            }
        }

    @Test fun repeatOfAWaitingOrStoredMessageIsKnown() {
        assertEquals("waiting", 1, known("http://m/1", 1, "130, 'T1', 'http://m/1', 1, NULL"))
        assertEquals("stored", 1, known("http://m/1", 1, "132, 'T1', 'http://m/1', 1, NULL"))
        assertEquals("failed download", 1, known("http://m/1", 1, "130, 'T1', 'http://m/1', 1, -1"))
        assertEquals("marked unavailable", 1, known("http://m/1", 1, "130, 'T1', 'http://m/1', 1, -2"))
    }

    /** The transaction id takes no part: a reused one never hides a new message. */
    @Test fun newMessagesStayNew() {
        assertEquals("new place", 0, known("http://m/2", 1, "132, 'T1', 'http://m/1', 1, NULL"))
        assertEquals("new place after an unavailable one", 0, known("http://m/2", 1, "130, 'T1', 'http://m/1', 1, -2"))
        assertEquals("same place, other SIM", 0, known("http://m/1", 2, "132, 'T1', 'http://m/1', 1, NULL"))
        assertEquals("a sent message", 0, known("http://m/1", 1, "128, 'T1', 'http://m/1', 1, NULL"))
    }
}
