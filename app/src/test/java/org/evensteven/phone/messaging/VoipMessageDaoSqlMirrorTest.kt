package org.evensteven.phone.messaging

import org.evensteven.counterjoin.CjStatus
import org.evensteven.counterjoin.CounterJoinPacer
import org.evensteven.counterjoin.CounterJoinProgress
import org.evensteven.counterjoin.CounterJoinRequest
import org.evensteven.counterjoin.CounterJoinSender
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.ui.messages.MessageStatusKind
import org.evensteven.phone.ui.messages.toMessageItemUi
import org.evensteven.phone.model.VoipMessageStatus
import java.sql.Connection
import java.sql.DriverManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #851 Store B SQL-seam mirror (sqlite-jdbc): the encrypted VoIP message store
 * must keep the legacy SQLite semantics exactly, but the queries now live as
 * Room `@Query` annotations which a host JVM cannot execute through Room.
 *
 * Following the repo pattern (CallLogOrdering609Test,
 * CarrierOrderingSqlMirror609Test): the LIVE SQL is read from
 * `VoipMessageDao`'s source and executed against a JDBC sqlite mirror of the
 * committed Room schema (`eventlog/schemas/...VoipMessagesDatabase/3.json`).
 * A changed ORDER BY, LIMIT placement, MAX(rowid) or predicate in the DAO is
 * what runs here - no stale copy.
 *
 * Pinned semantics:
 * - per-thread reads: newest first by rowid (#609) with the LIMIT applied
 *   BEFORE the caller's reverse (so a cap keeps the newest N, not the oldest);
 * - conversation list: preview identity is the latest INSERTED row
 *   (MAX(rowid)), list ordered by rowid DESC, unread = is_read = 0 count;
 * - rowid is the display order and stays stable on a same-id
 *   UPDATE (never DELETE+INSERT);
 * - startup reconcile sees only SIP_SIMPLE QUEUED/SENDING rows;
 * - merged-order seqs are AUTOINCREMENT (no reuse) and insert-if-absent.
 */
class VoipMessageDaoSqlMirrorTest {

    private val daoSource = VoipMessageDaoSql.source

    private var connection: Connection? = null

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        connection = DriverManager.getConnection("jdbc:sqlite::memory:")
        connection!!.createStatement().use { st ->
            // Mirror of eventlog/schemas/org.evensteven.phone.eventlog.messages.VoipMessagesDatabase/3.json
            st.execute(
                """
                CREATE TABLE voip_messages (
                    id TEXT NOT NULL PRIMARY KEY,
                    thread_key TEXT NOT NULL,
                    account_id TEXT NOT NULL,
                    remote_address TEXT NOT NULL,
                    remote_display_name TEXT NOT NULL,
                    body TEXT NOT NULL,
                    direction TEXT NOT NULL,
                    status TEXT NOT NULL,
                    transport TEXT NOT NULL,
                    timestamp_ms INTEGER NOT NULL,
                    is_read INTEGER NOT NULL,
                    error_detail TEXT NOT NULL,
                    send_attempt_started INTEGER NOT NULL DEFAULT 0,
                    copy_id TEXT
                )
                """.trimIndent()
            )
            st.execute("CREATE INDEX idx_voip_msg_thread_ts ON voip_messages(thread_key, timestamp_ms)")
            st.execute(
                """
                CREATE TABLE merged_conv_seq (
                    seq INTEGER PRIMARY KEY AUTOINCREMENT,
                    source TEXT NOT NULL,
                    source_id TEXT NOT NULL
                )
                """.trimIndent()
            )
            st.execute("CREATE UNIQUE INDEX index_merged_conv_seq_source_source_id ON merged_conv_seq(source, source_id)")
        }
    }

    @After
    fun tearDown() {
        connection?.close()
    }

    private fun conn(): Connection = connection!!

    private fun sqlOf(funName: String) = VoipMessageDaoSql.of(funName)

    private fun bind(sql: String, params: Map<String, String>) = VoipMessageDaoSql.bind(sql, params)

    private fun execute(sql: String): List<List<Any?>> =
        conn().createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                val out = mutableListOf<List<Any?>>()
                while (rs.next()) out.add((1..rs.metaData.columnCount).map { rs.getObject(it) })
                out
            }
        }

    private fun update(sql: String): Int = conn().createStatement().use { it.executeUpdate(sql) }

    private fun insert(
        id: String,
        thread: String,
        timestampMs: Long,
        status: String = "RECEIVED",
        transport: String = "SIP_SIMPLE",
        isRead: Int = 0,
        direction: String = "INCOMING",
        body: String = "fixture $id",
        account: String = "acc-1",
    ) {
        conn().createStatement().use { st ->
            st.execute(
                "INSERT INTO voip_messages VALUES ('$id','$thread','$account','100@pbx.example'," +
                    "'Peer','$body','$direction','$status','$transport',$timestampMs,$isRead,'',0,NULL)"
            )
        }
    }

    private fun ids(rows: List<List<Any?>>): List<String> = rows.map { it[0] as String }

    @Test
    fun restartWhileSecondOfThreePiecesIsAwaitingAnAnswer() {
        val id = SipMessageOutcomePolicy.TRACKED_PIECES_ROW_PREFIX + "one"
        val queued = SipMessageOutcomePolicy.TRACKED_PIECES_ROW_PREFIX + "two"
        for (row in listOf(id, queued)) insert(row, "thread", 1, status = "QUEUED", direction = "OUTGOING")
        var now = 0L
        val timers = mutableListOf<Pair<Long, () -> Unit>>()
        val events = mutableListOf<String>()
        val sender = CounterJoinSender(
            clockMs = { now }, pacer = CounterJoinPacer({ now }), confirmTimeoutMs = 90_000,
            schedule = { delay, fn -> timers += delay to fn },
            sendPiece = { _, body -> events += "send $body"; body },
            report = { row, progress ->
                check(progress is CounterJoinProgress.InProgress)
                events += "persist ${progress.kSent}"
                update(bind(sqlOf("markPieceSending"), mapOf(
                    "id" to "'$row'", "count" to "'${progress.kSent} of ${progress.m} sent'",
                ))) == 1
            },
            unclaimedStatus = { _, _, _ -> error("unexpected callback") },
        )
        val request = CounterJoinRequest(id, "account", "peer", "peer")
        sender.start(request, listOf("first", "second", "third"))
        sender.start(request.copy(rowId = queued), listOf("queued-first", "queued-second"))
        sender.onStatus("first", CjStatus.SENT, "")
        now = 5000
        timers.single { it.first == now }.second()
        assertEquals(listOf("persist 0", "send first", "persist 1", "persist 1", "send second"), events)

        // Process death loses every engine callback and pending timer. Only SQLite survives.
        timers.clear()
        fun recover(rowId: String): SipMessageOutcomePolicy.Update? {
            val row = execute("SELECT status, error_detail FROM voip_messages WHERE id='$rowId'").single()
            return SipMessageOutcomePolicy.afterRestart(rowId, VoipMessageStatus.valueOf(row[0] as String), row[1] as String)
        }
        val recovered = requireNotNull(recover(id))
        assertEquals(SipMessageOutcomePolicy.Update(VoipMessageStatus.UNKNOWN, "1 of 3 sent"), recovered)
        val bubble = VoipMessage(
            id, "thread", "account", "peer", "Peer", "original text",
            VoipMessageDirection.OUTGOING, recovered.status, errorDetail = recovered.errorDetail,
        ).toMessageItemUi(id)
        assertEquals(MessageStatusKind.UNKNOWN, bubble.status)
        assertFalse(bubble.canRetry)
        assertEquals(VoipMessageStatus.FAILED, recover(queued)?.status)
        assertEquals(listOf("send first", "send second"), events.filter { it.startsWith("send ") })
    }

    @Test
    fun perThreadReadKeepsNewestLimitThenReverses() {
        insert("a", "t1", 1000)
        insert("b", "t1", 1000)
        insert("c", "t1", 1000)
        insert("other", "t2", 2000)

        val sql = bind(sqlOf("forThread"), mapOf("threadKey" to "'t1'", "limit" to "2"))
        // DESC first (newest inserted first), LIMIT 2, then the repository reverses.
        assertEquals(listOf("b", "c"), ids(execute(sql)).reversed())
    }

    @Test
    fun conversationPreviewIsLatestInsertedNotWallNewest() {
        insert("m1", "t1", 2000, isRead = 1)
        insert("m2", "t1", 1000, isRead = 0, body = "fixture second")
        insert("m3", "t2", 500, isRead = 0)

        val rows = execute(sqlOf("conversations"))
        // rowid DESC: thread t2 first, then t1.
        assertEquals(listOf("t2", "t1"), rows.map { it[0] as String })
        val t1 = rows.first { it[0] == "t1" }
        assertEquals("preview must be the latest inserted row, not the wall-newest", "m2", t1[8] as String)
        assertEquals("fixture second", t1[4] as String)
        assertEquals(1, (t1[7] as Number).toInt())
        assertEquals(1, (rows.first { it[0] == "t2" }[7] as Number).toInt())
    }

    @Test
    fun conversationPreviewCarriesStatusAndDirectionOfLatestInsertedRow() {
        insert("old-failed", "t1", 2000, status = "FAILED", direction = "OUTGOING")
        insert("latest-incoming", "t1", 1000, status = "RECEIVED", direction = "INCOMING")
        insert("old-incoming", "t2", 3000, status = "RECEIVED", direction = "INCOMING")
        insert("latest-rejected", "t2", 500, status = "REJECTED", direction = "OUTGOING")

        val rows = execute(sqlOf("conversations"))
        val t1 = rows.single { it[0] == "t1" }
        val t2 = rows.single { it[0] == "t2" }
        assertEquals("latest-incoming", t1[8])
        assertEquals("RECEIVED", t1[9])
        assertEquals("INCOMING", t1[10])
        assertEquals("latest-rejected", t2[8])
        assertEquals("REJECTED", t2[9])
        assertEquals("OUTGOING", t2[10])
    }

    @Test
    fun incomingPreviewCannotHideASendWhetherItSettlesBeforeOrAfterTheReply() {
        for (transport in listOf("SIP_SIMPLE", "VOIP_SMS_GATEWAY")) {
            for (status in listOf("FAILED", "REJECTED", "UNKNOWN")) {
                checkSendAndReply(transport, status, replyFirst = true)
                checkSendAndReply(transport, status, replyFirst = false)
            }
        }
    }

    private fun checkSendAndReply(transport: String, status: String, replyFirst: Boolean) {
        val thread = "thread-$transport-$status-$replyFirst"
        val send = "send-$thread"
        val reply = "reply-$thread"
        fun snapshot() = execute(sqlOf("conversations")).single { it[0] == thread }
        fun receive() = insert(reply, thread, 100, transport = transport, body = "reply")
        insert(send, thread, 200, "SENDING", transport, isRead = 1, direction = "OUTGOING")
        if (replyFirst) receive()
        val params = mapOf("id" to "'$send'", "status" to "'$status'", "errorDetail" to "''")
        assertEquals(1, update(bind(sqlOf("updateStatus"), params)))
        if (!replyFirst) receive()

        val beforeRead = snapshot()
        assertEquals("reply", beforeRead[4])
        assertEquals(listOf(1, reply, "RECEIVED", "INCOMING"), beforeRead.subList(7, 11))
        assertEquals(listOf(send, status, transport, 1), beforeRead.drop(11))
        assertEquals(1, update(bind(sqlOf("markThreadRead"), mapOf("threadKey" to "'$thread'"))))
        val read = snapshot()
        assertEquals(0, read[7])
        assertEquals(beforeRead.drop(8), read.drop(8))
        assertEquals(1, update(bind(sqlOf("deleteById"), mapOf("id" to "'$send'"))))
        val afterDelete = snapshot()
        assertEquals(read.take(11), afterDelete.take(11))
        assertEquals(listOf(null, null, null, 0), afterDelete.drop(11))
    }

    @Test
    fun resolvingAnOlderFailureClearsItWithoutDisplacingThePreview() {
        insert("send", "t", 1, status = "FAILED", direction = "OUTGOING", isRead = 1)
        insert("success", "t", 2, status = "DELIVERED", direction = "OUTGOING", isRead = 1)
        insert("reply", "t", 3)
        fun row() = execute(sqlOf("conversations")).single()
        assertEquals(listOf("send", "FAILED", "SIP_SIMPLE", 1), row().drop(11))
        val params = mapOf("id" to "'send'", "status" to "'DELIVERED'", "errorDetail" to "''")
        assertEquals(1, update(bind(sqlOf("updateStatus"), params)))
        val settled = row()
        assertEquals("reply", settled[8])
        assertEquals(listOf(null, null, null, 0), settled.drop(11))
    }

    @Test
    fun sipAcceptanceDoesNotPutNotConfirmedUnderAReply() {
        insert("send", "t", 100, status = "SENT", direction = "OUTGOING", isRead = 1)
        fun row() = execute(sqlOf("conversations")).single()
        assertEquals(listOf("send", "SENT", "OUTGOING"), row().subList(8, 11))
        insert("reply", "t", 200)
        val afterReply = row()
        assertEquals(listOf(1, "reply", "RECEIVED", "INCOMING"), afterReply.subList(7, 11))
        assertEquals(listOf(null, null, null, 0), afterReply.drop(11))
    }

    @Test
    fun retryClearsOnlyItsOwnOutcomeAndAnotherFailureRemains() {
        insert("first", "t", 10, status = "FAILED", direction = "OUTGOING", isRead = 1)
        insert("retry", "t", 20, status = "REJECTED", direction = "OUTGOING", isRead = 1)
        insert("reply", "t", 30)
        fun failures() = ids(execute(bind(sqlOf("unresolvedSends"), mapOf("threadKey" to "'t'"))))
        fun settle(status: String) {
            val params = mapOf("id" to "'retry'", "status" to "'$status'", "errorDetail" to "''")
            assertEquals(1, update(bind(sqlOf("updateStatus"), params)))
        }
        assertEquals(listOf("retry", "first"), failures())
        settle("SENDING")
        assertEquals(listOf("first"), failures())
        settle("REJECTED")
        assertEquals(listOf("retry", "first"), failures())
        settle("DELIVERED")
        assertEquals(listOf("first"), failures())
        assertEquals("first", execute(sqlOf("conversations")).single()[11])
    }

    /** Through the thread index every text costs a page read and decrypt; a long history then blocks the store. */
    @Test
    fun conversationListCountsUnreadInOnePassWithoutTheThreadIndex() {
        conn().createStatement().use { it.execute("CREATE INDEX IF NOT EXISTS mirror_thread_ts ON voip_messages (thread_key, timestamp_ms)") }
        val plan = execute("EXPLAIN QUERY PLAN " + sqlOf("conversations")).map { it.last().toString() }
        assertTrue("$plan", plan.none { "CORRELATED" in it || "USING INDEX" in it || "USING COVERING INDEX" in it })
        assertEquals("$plan", 1, plan.count { it.startsWith("SCAN") && "voip_messages" in it })
    }

    @Test
    fun conversationWithoutUnreadTextsCountsZero() {
        insert("m1", "t1", 1000, isRead = 1)
        assertEquals(0, (execute(sqlOf("conversations")).single()[7] as Number).toInt())
    }

    /** The thread merge at every start reads an address once, and moves all its texts of that line, no others. */
    @Test
    fun threadMergeReadsEachAddressOnceAndMovesOnlyItsTexts() {
        insert("m1", "old", 1000, account = "acc")
        insert("m2", "old", 2000, account = "acc")
        insert("m3", "keep", 3000, account = "acc")
        insert("m4", "old", 4000, account = "other")
        val rows = execute(bind(sqlOf("threadAddresses"), mapOf("accountId" to "'acc'")))
        assertEquals(2, rows.size)
        val old = rows.single { it[1] == "old" }
        val moved = update(
            bind(
                sqlOf("updateThreadIdentity"),
                mapOf(
                    "accountId" to "'acc'", "oldAddress" to "'${old[0]}'", "oldKey" to "'old'",
                    "newAddress" to "'100@pbx.example'", "newKey" to "'new'"
                )
            )
        )
        assertEquals(2, moved)
        assertEquals(
            listOf("new", "new", "keep", "old"),
            execute("SELECT thread_key FROM voip_messages ORDER BY id").map { it[0] }
        )
    }

    @Test
    fun markThreadReadOnlyFlipsUnreadRows() {
        insert("u1", "t1", 1000, isRead = 0)
        insert("r1", "t1", 1001, isRead = 1)
        insert("u2", "t2", 1002, isRead = 0)
        update(bind(sqlOf("markThreadRead"), mapOf("threadKey" to "'t1'")))
        val rows = execute("SELECT id, is_read FROM voip_messages ORDER BY id")
        assertEquals(listOf<Any?>("r1", 1), rows[0])
        assertEquals(listOf<Any?>("u1", 1), rows[1])
        assertEquals(listOf<Any?>("u2", 0), rows[2])
    }

    @Test
    fun reconcileSeesOnlySipSimplePendingRows() {
        insert("sip-sending", "t", 1, status = "SENDING", transport = "SIP_SIMPLE")
        insert("sip-queued", "t", 2, status = "QUEUED", transport = "SIP_SIMPLE")
        insert("sip-sent", "t", 3, status = "SENT", transport = "SIP_SIMPLE")
        insert("provider-sending", "t", 4, status = "SENDING", transport = "VOIP_SMS_GATEWAY")
        val sql = bind(
            sqlOf("rowsWithStatus"),
            mapOf("transport" to "'SIP_SIMPLE'", "statuses" to "'QUEUED','SENDING'"),
        )
        assertEquals(setOf("sip-sending", "sip-queued"), execute(sql).map { it[0] as String }.toSet())
    }

    @Test
    fun statusUpdateAndBoundedStatusReadKeepNewestFirst() {
        insert("o1", "t", 1000, status = "SENDING", transport = "VOIP_SMS_GATEWAY")
        insert("o2", "t", 2000, status = "SENDING", transport = "VOIP_SMS_GATEWAY")
        insert("o3", "t", 3000, status = "SENDING", transport = "VOIP_SMS_GATEWAY")
        update(bind(sqlOf("updateStatus"), mapOf("id" to "'o1'", "status" to "'FAILED'", "errorDetail" to "'SIP 500 fixture'")))
        assertEquals(
            listOf("o1", "FAILED", "SIP 500 fixture"),
            execute("SELECT id, status, error_detail FROM voip_messages WHERE id = 'o1'").single(),
        )
        val sql = bind(
            sqlOf("byStatus"),
            mapOf("accountId" to "'acc-1'", "status" to "'SENDING'", "limit" to "2"),
        )
        // Newest first, bounded by 2, then the repository reverses.
        assertEquals(listOf("o2", "o3"), ids(execute(sql)).reversed())
    }

    @Test
    fun statusReadOverEveryLineIsNotLimitedToOneAccount() {
        insert("o1", "t", 1, status = "SENDING", account = "gone")
        insert("o2", "t", 2, status = "SENT", account = "gone")
        insert("o3", "t", 3, status = "SENDING")
        val sql = bind(sqlOf("byStatusOnEveryLine"), mapOf("status" to "'SENDING'", "limit" to "200"))
        assertEquals(listOf("o1", "o3"), ids(execute(sql)).reversed())
    }

    @Test
    fun sendAttemptMarkTellsWhetherTheMessageIsStored() {
        insert("o1", "t", 1, status = "SENDING")
        insert("o2", "t", 2, status = "SENDING")
        fun mark(id: String, on: Int) =
            update(bind(sqlOf("setSendAttemptStarted"), mapOf("id" to "'$id'", "started" to "$on")))
        fun marked(id: String) =
            (execute(bind(sqlOf("sendAttemptStarted"), mapOf("id" to "'$id'"))).single()[0] as Number).toInt()

        assertEquals("no row, so the text must not leave", 0, mark("not-stored", 1))
        assertEquals(1, mark("o1", 1))
        assertEquals(listOf(1, 0), listOf(marked("o1"), marked("o2")))
        mark("o1", 0)
        assertEquals(0, marked("o1"))
    }

    @Test
    fun deleteThreadRemovesEveryRowOfThatThreadOnly() {
        insert("x1", "t1", 1)
        insert("x2", "t1", 2)
        insert("y1", "t2", 3)
        update(bind(sqlOf("deleteThread"), mapOf("threadKey" to "'t1'")))
        assertEquals(listOf("y1"), ids(execute("SELECT id FROM voip_messages")))
    }

    @Test
    fun sameIdUpdateKeepsRowid() {
        insert("same", "t1", 1000)
        insert("later", "t1", 1000)
        conn().createStatement().use { st ->
            st.execute("UPDATE voip_messages SET body = 'fixture changed' WHERE id = 'same'")
        }
        val rowids = execute("SELECT id, rowid FROM voip_messages ORDER BY rowid").map { it[0] as String }
        assertEquals("UPDATE must not move the row to the newest tie", listOf("same", "later"), rowids)
        assertEquals(
            "preview of the thread stays the latest inserted row",
            "later",
            execute(bind(sqlOf("conversations"), emptyMap())).single()[8] as String,
        )
    }

    @Test
    fun upsertDeclarationIsTheRowidPreservingKind() {
        // The JVM mirror cannot execute Room's generated adapter; pin the
        // declaration so a switch to INSERT OR REPLACE (new rowid) is red.
        assertTrue(daoSource.contains("@Upsert"))
        assertFalse(daoSource.contains("OnConflictStrategy.REPLACE"))
    }

    @Test
    fun mergedSeqsAreAutoincrementAndInsertIfAbsent() {
        // @Insert has no @Query SQL; pin the declared conflict strategy and mirror it.
        assertTrue(daoSource.contains("@Insert(onConflict = OnConflictStrategy.IGNORE)"))
        val insertSql = "INSERT OR IGNORE INTO merged_conv_seq (source, source_id) VALUES ('voip','m1')"
        update(insertSql)
        update(insertSql)
        update("INSERT OR IGNORE INTO merged_conv_seq (source, source_id) VALUES ('carrier','c1')")
        val seqs = execute("SELECT seq FROM merged_conv_seq ORDER BY seq").map { (it[0] as Number).toLong() }
        assertEquals("duplicate publication must not add a row", 2, seqs.size)
        assertTrue("AUTOINCREMENT values must be distinct and increasing", seqs[0] < seqs[1])
        update("DELETE FROM merged_conv_seq WHERE source = 'voip'")
        update("INSERT OR IGNORE INTO merged_conv_seq (source, source_id) VALUES ('voip','m2')")
        val after = execute("SELECT seq FROM merged_conv_seq ORDER BY seq").map { (it[0] as Number).toLong() }
        assertEquals(2, after.size)
        assertTrue("a pruned key's seq must never be reused", after.max() > seqs.max())
        assertTrue("the surviving seq must not change", after.contains(seqs[1]))
    }
}
