package org.evensteven.phone.messaging

import java.sql.Connection
import java.sql.DriverManager
import org.evensteven.phone.eventlog.messages.VoipMessageRow
import org.evensteven.phone.eventlog.messages.VoipMessagesDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * One short text that comes by SIP and through the voip.ms mailbox. The rows
 * are in a real SQLite table, asked with the store's own SQL; the
 * repository itself needs Android ([VoipMessageOrdering609Test] says why).
 */
class SmsCopiesTest {
    private val line = "line-a"
    private val peer = "+15195550001"
    private val noon = 1_760_000_000_000L
    private lateinit var db: Connection

    @Before
    fun setUp() {
        db = DriverManager.getConnection("jdbc:sqlite::memory:")
        execute(
            "CREATE TABLE voip_messages (id TEXT PRIMARY KEY, account_id TEXT, remote_address TEXT, body TEXT," +
                " direction TEXT, transport TEXT, timestamp_ms INTEGER)",
        )
        execute(VoipMessagesDatabase.ADD_COPY_ID_SQL)
    }

    @After
    fun tearDown() = db.close()

    private fun execute(sql: String, vararg args: String?) {
        db.prepareStatement(sql).use { s ->
            args.forEachIndexed { i, a -> s.setString(i + 1, a) }
            s.execute()
        }
    }

    private val rows = object : SmsCopies.Rows {
        private fun select(query: String, vararg args: Pair<String, String>): List<SmsCopies.Row> =
            db.prepareStatement(VoipMessageDaoSql.bind(VoipMessageDaoSql.of(query), args.toMap())).use { s ->
                val r = s.executeQuery()
                generateSequence {
                    if (r.next()) SmsCopies.Row(r.getString("id"), r.getString("remote_address"), r.getString("body"), r.getLong("timestamp_ms")) else null
                }.toList()
            }

        override fun unpaired(accountId: String, way: SmsCopies.Way, fromMs: Long, toMs: Long) = select(
            if (way == SmsCopies.Way.SIP) "unpairedSip" else "unpairedMailbox",
            "accountId" to "'$accountId'", "fromMs" to "$fromMs", "toMs" to "$toMs",
        ).asReversed()

        override fun pairedWith(accountId: String, copyId: String) =
            select("pairedWith", "accountId" to "'$accountId'", "copyId" to "'$copyId'").firstOrNull()

        override fun pair(rowId: String, copyId: String) =
            execute(VoipMessageDaoSql.bind(VoipMessageDaoSql.of("setCopyId"), mapOf("copyId" to "'$copyId'", "id" to "'$rowId'")))
    }

    /** A new [SmsCopies] each time: nothing may depend on memory, the app can be restarted between the copies. */
    private fun arrives(
        way: SmsCopies.Way, id: String, text: String, timeMs: Long,
        from: String = peer, account: String = line, short: Boolean = true,
    ): Boolean {
        if (short && SmsCopies(rows).isSecondCopy(account, way, id, from, text, timeMs)) return false
        val sip = way == SmsCopies.Way.SIP
        execute(
            "INSERT INTO voip_messages VALUES (?, ?, ?, ?, 'INCOMING', ?, CAST(? AS INTEGER), ?)",
            id, account, from, text, if (sip) "SIP_SIMPLE" else "VOIP_SMS_GATEWAY", timeMs.toString(),
            if (sip || !short) null else VoipMessageRow.COPY_EXPECTED,
        )
        return true
    }

    private fun sip(id: String, text: String, timeMs: Long, from: String = "5195550001@toronto.voip.ms", account: String = line) =
        arrives(SmsCopies.Way.SIP, id, text, timeMs, from, account)

    private fun mailbox(id: String, text: String, timeMs: Long, from: String = peer, short: Boolean = true) =
        arrives(SmsCopies.Way.MAILBOX, id, text, timeMs, from, short = short)

    private fun shown(): Int = db.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM voip_messages").getInt(1) }

    @Test
    fun `one text on both ways is shown once, whichever comes first`() {
        assertTrue(sip("s1", "Hello", noon + 2_000))
        assertFalse(mailbox("m1", "Hello", noon))
        assertTrue(mailbox("m2", "Bye\r\nnow", noon + 60_000))
        assertFalse(sip("s2", "Bye\nnow ", noon + 65_000))
        assertEquals(2, shown())
    }

    @Test
    fun `two equal texts stay two in every order of arrival`() {
        val copies = listOf<(String) -> Boolean>(
            { sip("s1$it", it, noon + 1_000) }, { sip("s2$it", it, noon + 31_000) },
            { mailbox("m1$it", it, noon) }, { mailbox("m2$it", it, noon + 30_000) },
        )
        val orders = copies.indices.flatMap { a -> copies.indices.flatMap { b -> copies.indices.flatMap { c -> copies.indices.map { d -> listOf(a, b, c, d) } } } }
            .filter { it.toSet().size == 4 }
        assertEquals(24, orders.size)
        for (order in orders) {
            val before = shown()
            order.forEach { copies[it]("ok $order") }
            assertEquals("order $order", before + 2, shown())
        }
    }

    @Test
    fun `two equal texts by one way only are both shown`() {
        assertTrue(mailbox("m1", "ok", noon))
        assertTrue(mailbox("m2", "ok", noon + 5_000))
        assertTrue(sip("s1", "yes", noon))
        assertTrue(sip("s2", "yes", noon + 5_000))
    }

    @Test
    fun `blank arrivals are never paired away`() {
        // #1114: a blank SIP arrival is a placeholder row (a text-less user
        // message, or one empty piece of a long text). It must keep its own
        // row even when another blank from the same sender is stored.
        assertTrue(mailbox("m1", "", noon))
        assertTrue("blank SIP piece keeps its row", sip("s1", "", noon + 1_000))
        assertTrue("a second blank piece keeps its row too", sip("s2", "  ", noon + 2_000))
        assertEquals(3, shown())
    }

    @Test
    fun `an equal text outside the time, from another sender or on another line is shown`() {
        assertTrue(mailbox("m1", "ok", noon))
        assertTrue("later than any SIP delay", sip("s1", "ok", noon + SmsCopies.MAX_SIP_DELAY_MS + 1))
        assertTrue("before voip.ms had it", sip("s2", "ok", noon - SmsCopies.CLOCK_DIFFERENCE_MS - 1))
        assertTrue(sip("s3", "ok", noon, from = "5195550002@toronto.voip.ms"))
        assertTrue(sip("s4", "ok", noon, account = "line-b"))
        assertTrue(sip("s5", "OK", noon))
        assertFalse("the edge still fits", sip("s6", "ok", noon + SmsCopies.MAX_SIP_DELAY_MS))
    }

    @Test
    fun `a sender that is no phone number is recognised`() {
        assertTrue(sip("s1", "Code 1234", noon + 1_000, from = "72975@toronto.voip.ms"))
        assertFalse(mailbox("m1", "Code 1234", noon, from = "+72975"))
    }

    @Test
    fun `a picture message is no copy of a text and takes none`() {
        assertTrue(mailbox("m1", "look", noon, short = false))
        assertTrue(sip("s1", "look", noon + 1_000))
    }

    @Test
    fun `the same SIP message again is no new text, but a used id with a later text is`() {
        assertTrue(mailbox("m1", "ok", noon))
        assertFalse(sip("7", "ok", noon + 1_000))
        assertFalse(sip("7", "ok", noon + 20_000))
        assertTrue("other text", sip("7", "new", noon + 30_000))
        assertTrue("same words on another day", mailbox("m2", "ok", noon + 86_400_000))
        execute("DELETE FROM voip_messages WHERE id IN ('7', 'm2')")
        assertTrue(sip("7", "ok", noon + 86_400_000))
    }

    @Test
    fun `asking without recording leaves the pair to be made`() {
        assertTrue(mailbox("m1", "ok", noon))
        assertTrue(SmsCopies(rows).isSecondCopy(line, SmsCopies.Way.SIP, "s1", peer, "ok", noon, record = false))
        assertFalse("still free for the one that is stored first", sip("s2", "ok", noon))
        assertTrue(sip("s1", "ok", noon))
    }

    @Test
    fun `an empty id is no copy`() {
        assertTrue(mailbox("m1", "ok", noon))
        assertEquals(null, rows.pairedWith(line, ""))
    }
}
