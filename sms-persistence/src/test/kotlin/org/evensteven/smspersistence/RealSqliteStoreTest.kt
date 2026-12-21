package org.evensteven.smspersistence

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.Collections
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Runs the persistence SQL against actual SQLite via sqlite-jdbc, not the
 * in-memory double: two connections racing, crash before/after COMMIT, the
 * same reference on two subscriptions, reboot and notification idempotence.
 * Synthetic data only.
 */
class RealSqliteStoreTest {
    private lateinit var path: Path
    private val connections = mutableListOf<Connection>()

    @Before
    fun setUp() {
        path = Files.createTempFile("sms-store", ".db")
    }

    @After
    fun tearDown() {
        connections.forEach { runCatching { it.close() } }
        connections.clear()
        Files.deleteIfExists(path)
    }

    private fun connection(): Connection =
        DriverManager.getConnection("jdbc:sqlite:$path").also { connection ->
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout = 5000")
            }
            connections += connection
        }

    private fun store(): SqliteSmsStore = SqliteSmsStore(JdbcSqlDatabase(connection()))

    private fun scalar(connection: Connection, sql: String): Long =
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { result ->
                result.next()
                result.getLong(1)
            }
        }

    private fun message(
        subscriptionId: Int = 1,
        sender: String = "+100",
        reference: Int = 7,
        body: String = "hello",
        receivedAt: Long = 10L,
        generation: Long = 0L,
        providerId: Long? = null,
    ) = StoredMessage(subscriptionId, sender, reference, body, receivedAt,
        generation, providerId)

    @Test
    fun redeliveryIsIdempotentOnRealSqlite() {
        val store = store()
        assertEquals(InsertResult.INSERTED, store.insert(message()))
        assertEquals(InsertResult.DUPLICATE,
            store.insert(message(body = "overwrite")))
        assertEquals(1, store.count())
        assertEquals("hello", store.unread().single().message.body)
    }

    @Test
    fun twoConnectionsRacingForOneMessageStoreExactlyOneRow() {
        val stores = listOf(store(), store())
        val barrier = CyclicBarrier(2)
        val outcomes = Collections.synchronizedList(mutableListOf<InsertResult>())
        val threads = stores.map { store ->
            thread {
                barrier.await()
                outcomes.add(store.insert(message()))
            }
        }
        threads.forEach { it.join(10_000); check(!it.isAlive) }
        assertEquals(listOf(InsertResult.DUPLICATE, InsertResult.INSERTED),
            outcomes.sortedBy { it.name })
        assertEquals(1, stores.first().count())
    }

    @Test
    fun crashBeforeCommitLeavesNoRow() {
        val database = JdbcSqlDatabase(connection())
        SqliteSmsStore(database) // Commit the schema before simulating an interrupted write.
        assertThrows(SimulatedCrash::class.java) {
            database.transaction {
                database.execute(SmsSchema.INSERT,
                    listOf(1, "+100", 8, "crash", 20L, 0L, null))
                throw SimulatedCrash("before commit")
            }
        }
        val store = store()
        assertEquals(0, store.count())
        assertEquals(InsertResult.INSERTED, store.insert(message(reference = 8)))
        assertEquals(1, store.count())
    }

    @Test
    fun committedRowSurvivesConnectionLoss() {
        val store = store()
        assertEquals(InsertResult.INSERTED, store.insert(message()))
        connections.forEach { it.close() }
        connections.clear() // "crash": the row was committed, no clean shutdown
        val reopened = store()
        assertEquals(1, reopened.count())
        assertEquals(InsertResult.DUPLICATE, reopened.insert(message()))
        assertEquals(1, reopened.count())
    }

    @Test
    fun sameReferenceOnTwoSubscriptionsIsIsolated() {
        val store = store()
        assertEquals(InsertResult.INSERTED, store.insert(message(subscriptionId = 1)))
        assertEquals(InsertResult.INSERTED, store.insert(message(subscriptionId = 2)))
        assertEquals(2, store.count())
        assertEquals(listOf(1), store.unread(1).map { it.message.subscriptionId })
        assertEquals(listOf(2), store.unread(2).map { it.message.subscriptionId })
        assertTrue(store.unread(3).isEmpty())
    }

    @Test
    fun rebootKeepsRowsAndMarkersAndRedeliveryIsDuplicate() {
        val store = store()
        store.insert(message())
        store.recordCompleted(CompletedMarker(1, "+100", 7, 0, 100))
        connections.forEach { it.close() }
        connections.clear()
        val reopened = store()
        assertEquals(1, reopened.count())
        assertEquals(InsertResult.DUPLICATE, reopened.insert(message()))
        assertEquals(1, reopened.count())
        assertEquals(1, reopened.completedMarkers(0).size)
    }

    @Test
    fun notificationIdempotenceOnRealSqlite() {
        val store = store()
        store.insert(message())
        val id = store.unread().single().id
        store.onAlert(id, 1)
        store.onAlert(id, 2)
        assertEquals(1, store.unread().size)
        assertTrue(store.markRead(id))
        assertEquals(0, store.unread().size)
        assertEquals(1, store.count())
    }

    @Test
    fun reusedReferenceWithNewGenerationIsKept() {
        val store = store()
        assertEquals(InsertResult.INSERTED, store.insert(message(generation = 0)))
        assertEquals(InsertResult.INSERTED,
            store.insert(message(body = "new", generation = 500, receivedAt = 5L)))
        assertEquals(2, store.count())
        // Insertion order primary: the newer arrival keeps its place although
        // its wall stamp jumped backwards (issue #609).
        assertEquals(listOf("hello", "new"),
            store.unread().map { it.message.body })
        assertEquals(listOf(1L, 2L), store.unread().map { it.id })
    }

    @Test
    fun interleavedMultipartArrivalsOnTwoConnectionsStoreEachMessageOnce() {
        val stores = listOf(store(), store())
        val pending = mutableMapOf<Int, MutableMap<Int, String>>()
        val delivered = mutableListOf<Pair<Int, String>>()
        val arrivals = listOf(
            Triple(0, 0, "A0"), Triple(1, 0, "B0"),
            Triple(0, 1, "A1"), Triple(1, 1, "B1"),
        )
        arrivals.forEachIndexed { order, (reference, index, body) ->
            val parts = pending.getOrPut(reference) { mutableMapOf() }
            parts[index] = body
            if (parts.size == 2) {
                val assembled = parts[0] + parts[1]
                assertEquals(InsertResult.INSERTED,
                    stores[order % 2].insert(message(reference = reference,
                        body = assembled, generation = reference.toLong())))
                delivered += reference to assembled
                pending.remove(reference)
            }
        }
        assertEquals(listOf(0 to "A0A1", 1 to "B0B1"), delivered)
        assertEquals(2, stores.first().count())
        // duplicate delivery of the completed messages is ignored
        delivered.forEach { (reference, body) ->
            assertEquals(InsertResult.DUPLICATE,
                stores.first().insert(message(reference = reference,
                    body = body, generation = reference.toLong())))
        }
        assertEquals(2, stores.first().count())
    }

    @Test
    fun rollbackOnOneConnectionThenRetryOnAnother() {
        val database = JdbcSqlDatabase(connection())
        SqliteSmsStore(database) // Commit the schema before simulating an interrupted write.
        assertThrows(SimulatedCrash::class.java) {
            database.transaction {
                database.execute(SmsSchema.INSERT,
                    listOf(1, "+100", 11, "x", 1L, 0L, null))
                throw SimulatedCrash("crash before commit")
            }
        }
        val other = store()
        assertEquals(0, other.count())
        assertEquals(InsertResult.INSERTED, other.insert(message(reference = 11)))
        assertEquals(1, other.count())
    }

    @Test
    fun markerCacheIsBoundedByPruning() {
        val store = store()
        for (i in 0 until 300) {
            store.recordCompleted(
                CompletedMarker(1, "+100", i, i.toLong(), i.toLong()))
        }
        assertEquals(300, store.completedMarkers(0).size)
        assertEquals(100, store.pruneCompleted(before = 100))
        assertEquals(200, store.completedMarkers(0).size)
        assertEquals(200, store.pruneCompleted(before = 300))
        assertEquals(0, store.completedMarkers(0).size)
    }

    @Test
    fun saveAssembledIsAtomic() {
        val database = JdbcSqlDatabase(connection())
        SqliteSmsStore(database) // Commit the schema before simulating an interrupted write.
        assertThrows(SimulatedCrash::class.java) {
            database.transaction {
                database.execute(SmsSchema.INSERT,
                    listOf(1, "+100", 12, "x", 1L, 0L, null))
                database.execute(SmsSchema.RECORD_COMPLETED,
                    listOf(1, "+100", 12, 0L, 1L))
                throw SimulatedCrash("role loss before commit")
            }
        }
        val store = store()
        assertEquals(0, store.count())
        assertEquals(0, store.completedMarkers(0).size)
        assertEquals(InsertResult.INSERTED,
            store.saveAssembled(message(reference = 12),
                CompletedMarker(1, "+100", 12, 0, 1)))
        assertEquals(1, store.count())
        assertEquals(1, store.completedMarkers(0).size)
    }

    @Test
    fun decideAlertHasOneWinnerAcrossTwoConnections() {
        val stores = listOf(store(), store())
        stores[0].insert(message())
        val barrier = CyclicBarrier(2)
        val decisions = Collections.synchronizedList(mutableListOf<Boolean>())
        val threads = stores.map { store ->
            thread {
                barrier.await()
                decisions.add(store.decideAlert(message(), 10))
            }
        }
        threads.forEach { it.join(10_000); check(!it.isAlive) }
        assertEquals(1, decisions.count { it })
        assertEquals(1, scalar(connection(), "SELECT COUNT(*) FROM sms_alert"))
        assertEquals(1, stores[0].count())
    }

    @Test
    fun contactRemovalDoesNotAffectTheAlertDecision() {
        val stores = listOf(store(), store())
        stores[0].insert(message())
        val contacts = mutableMapOf("+100" to "Alice")
        val barrier = CyclicBarrier(3)
        val decisions = Collections.synchronizedList(mutableListOf<Boolean>())
        val remover = thread {
            barrier.await()
            contacts.remove("+100")
        }
        // Two deciders on separate connections race for the same alert
        // while the contact is removed.
        val deciders = stores.map { store ->
            thread {
                barrier.await()
                decisions.add(store.decideAlert(message(), 10))
            }
        }
        remover.join(10_000); check(!remover.isAlive)
        deciders.forEach { it.join(10_000); check(!it.isAlive) }
        assertTrue(contacts.isEmpty())
        assertEquals(1, decisions.count { it })
        assertEquals(1, stores[0].count())
        assertEquals(1, stores[0].unread().size)
    }

    @Test
    fun mixedMultipartMessagesAreStoredOnceEach() {
        val stores = listOf(store(), store())
        val totals = mapOf(0 to 3, 1 to 2, 2 to 1)
        val pending = mutableMapOf<Int, MutableMap<Int, String>>()
        val arrivals = listOf(
            Triple(0, 0, "A0"), Triple(1, 0, "B0"), Triple(2, 0, "C0"),
            Triple(0, 1, "A1"), Triple(1, 1, "B1"), Triple(0, 2, "A2"),
        )
        val delivered = mutableListOf<String>()
        arrivals.forEachIndexed { order, (reference, index, body) ->
            val parts = pending.getOrPut(reference) { mutableMapOf() }
            parts[index] = body
            if (parts.size == totals.getValue(reference)) {
                val assembled = (0 until totals.getValue(reference))
                    .joinToString("") { parts.getValue(it) }
                assertEquals(InsertResult.INSERTED,
                    stores[order % 2].insert(message(reference = reference,
                        body = assembled, generation = reference.toLong())))
                delivered += assembled
                pending.remove(reference)
            }
        }
        assertEquals(listOf("C0", "B0B1", "A0A1A2"), delivered)
        assertEquals(3, stores.first().count())
    }

    @Test
    fun repeatedDeliveriesAfterReopenStayIdempotent() {
        val message = message(reference = 50)
        val marker = CompletedMarker(1, "+100", 50, 0, 9)
        store().saveAssembled(message, marker)
        repeat(5) {
            connections.forEach { it.close() }
            connections.clear() // process death + restart
            assertEquals(InsertResult.DUPLICATE,
                store().saveAssembled(message, marker))
        }
        val reopened = store()
        assertEquals(1, reopened.count())
        assertEquals(1, reopened.completedMarkers(0).size)
    }

    @Test
    fun staleAlertAfterReadIsCanceled() {
        val store = store()
        store.insert(message())
        assertTrue(store.decideAlert(message(), 10))
        assertFalse(store.decideAlert(message(), 11))
        val id = store.unread().single().id
        assertTrue(store.markRead(id))
        assertFalse(store.decideAlert(message(), 12))
        assertTrue(store.cancelAlert(message()))
        assertEquals(0, scalar(connection(), "SELECT COUNT(*) FROM sms_alert"))
        assertEquals(1, store.count())
    }

    @Test
    fun parallelSendersStoreEveryMessage() {
        val workers = 8
        val barrier = CyclicBarrier(workers)
        val results = Collections.synchronizedList(
            mutableListOf<Pair<InsertResult, InsertResult>>())
        val threads = (0 until workers).map { n ->
            thread {
                val store = store()
                barrier.await()
                val own = store.insert(message(subscriptionId = n % 2 + 1,
                    sender = "+$n", reference = n, generation = 0))
                val shared = store.insert(message(sender = "+shared",
                    reference = 1))
                results.add(own to shared)
            }
        }
        threads.forEach { it.join(10_000); check(!it.isAlive) }
        assertTrue(results.all { it.first == InsertResult.INSERTED })
        assertEquals(1, results.count { it.second == InsertResult.INSERTED })
        assertEquals(workers + 1, store().count())
    }

    @Test
    fun retransmitAfterRestartIsNotStoredTwice() {
        val message = message(reference = 60)
        val marker = CompletedMarker(1, "+100", 60, 0, 1000)
        store().saveAssembled(message, marker)
        connections.forEach { it.close() }
        connections.clear() // restart
        assertEquals(InsertResult.DUPLICATE, store().saveAssembled(message, marker))
        assertEquals(1, store().count())
    }

    @Test
    fun sameReferenceCollisionKeepsTheFirstCommittedBody() {
        val store = store()
        assertEquals(InsertResult.INSERTED,
            store.insert(message(reference = 61, body = "first")))
        assertEquals(InsertResult.DUPLICATE,
            store.insert(message(reference = 61, body = "second")))
        assertEquals(listOf("first"), store.unread().map { it.message.body })
    }

    @Test
    fun rollbackLeavesTheInboxUnchanged() {
        val store = store()
        store.insert(message(reference = 62, body = "keep"))
        val database = JdbcSqlDatabase(connection())
        assertThrows(SimulatedCrash::class.java) {
            database.transaction {
                database.execute(SmsSchema.INSERT,
                    listOf(1, "+100", 62, "lost", 2L, 0L, null))
                database.execute(SmsSchema.RECORD_COMPLETED,
                    listOf(1, "+100", 62, 0L, 2L))
                throw SimulatedCrash("rollback")
            }
        }
        assertEquals(1, store.count())
        assertEquals(listOf("keep"), store.unread().map { it.message.body })
        assertEquals(0, store.completedMarkers(0).size)
    }

    @Test
    fun upgradePreservesReadAndUnreadRowsAndSupportsProviderIdentity() {
        val old = connection()
        old.createStatement().use { sql ->
            sql.execute(SmsSchema.CREATE.replace("provider_id INTEGER,", ""))
            for (i in 0..1) {
                sql.execute("INSERT INTO inbound_sms " +
                    "(subscription_id, sender, reference, body, received_at, unread) " +
                    "VALUES (1, '+100', $i, 'kept', 10, $i)")
            }
        }
        val upgraded = store()
        assertEquals(2, upgraded.count())
        assertEquals(listOf("kept"), upgraded.unread().map { it.message.body })
        assertEquals(null, upgraded.unread().single().message.providerId)
        upgraded.saveAssembled(message(reference = 71, providerId = 41L),
            CompletedMarker(1, "+100", 71, 0, 10))
        assertEquals(3, store().count())
        assertEquals(71, store().findByProviderId(41L)?.message?.reference)
    }

    @Test
    fun concurrentOwnersStoreOneInboxRow() {
        val stores = listOf(store(), store())
        val barrier = CyclicBarrier(2)
        val outcomes = Collections.synchronizedList(mutableListOf<InsertResult>())
        val threads = stores.mapIndexed { index, store ->
            thread {
                barrier.await()
                outcomes.add(store.saveAssembled(
                    message(reference = 70, providerId = index.toLong() + 1),
                    CompletedMarker(1, "+100", 70, 0, 1)))
            }
        }
        threads.forEach { it.join(10_000); check(!it.isAlive) }
        assertEquals(listOf(InsertResult.DUPLICATE, InsertResult.INSERTED),
            outcomes.sortedBy { it.name })
        assertEquals(1, stores.first().count())
        assertEquals(1, stores.first().completedMarkers(0).size)
        val winner = stores.first().unread().single().message.providerId
        assertTrue(winner == 1L || winner == 2L)
        assertEquals(70, store().findByProviderId(requireNotNull(winner))?.message?.reference)
    }

    // ------------------------------------------------- blocked/audit (#448)

    @Test
    fun blockedSmsIsIdempotentScopedAndOutsideInbox() {
        val store = store()

        assertEquals(InsertResult.INSERTED, store.saveBlockedSms(message()))
        assertEquals(InsertResult.DUPLICATE, store.saveBlockedSms(message()))
        assertEquals(
            InsertResult.INSERTED,
            store.saveBlockedSms(message(subscriptionId = 2, reference = 8)))

        val blocked = store.blockedMessages(1)
        assertEquals(1, blocked.size)
        assertEquals("+100", blocked.single().message.sender)
        assertEquals(1, store.blockedMessages(2).size)
        // Blocked folder never enters inbox counts or unread.
        assertEquals(0, store.count())
        assertTrue(store.unread().isEmpty())
        assertTrue(store.unread(1).isEmpty())
    }

    @Test
    fun blockedRowsInsertedWithoutUnreadDefaultRead() {
        val store = store()
        connections.last().createStatement().use { statement ->
            statement.execute(
                "INSERT INTO blocked_sms" +
                    " (subscription_id, sender, reference, body, received_at, generation)" +
                    " VALUES (1, '+100', 7, 'hello', 10, 0)")
        }
        assertFalse(store.blockedMessages(1).single().unread)
    }

    @Test
    fun blockedLegacyUnreadRowsAreReadOnReopen() {
        val first = store()
        first.saveBlockedSms(message(reference = 7))
        // Simulate a pre-fix legacy row that kept unread=1.
        connections.last().createStatement().use { statement ->
            statement.execute("UPDATE blocked_sms SET unread = 1")
        }
        val reopened = SqliteSmsStore(JdbcSqlDatabase(connection()))
        assertFalse(reopened.blockedMessages(1).single().unread)
        // The migration is idempotent: a second init stays clean.
        val again = SqliteSmsStore(JdbcSqlDatabase(connection()))
        assertFalse(again.blockedMessages(1).single().unread)
    }

    @Test
    fun blockedLegacyTableDefaultRebuildsToRead() {
        val conn = connection()
        conn.createStatement().use { statement ->
            statement.execute(
                "CREATE TABLE blocked_sms (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "subscription_id INTEGER NOT NULL," +
                    "sender TEXT NOT NULL," +
                    "reference INTEGER NOT NULL," +
                    "body TEXT NOT NULL," +
                    "received_at INTEGER NOT NULL," +
                    "generation INTEGER NOT NULL DEFAULT 0," +
                    "provider_id INTEGER," +
                    "unread INTEGER NOT NULL DEFAULT 1," +
                    "UNIQUE (subscription_id, sender, reference, generation))")
            statement.execute(
                "INSERT INTO blocked_sms" +
                    " (subscription_id, sender, reference, body, received_at, generation)" +
                    " VALUES (1, '+100', 7, 'hello', 10, 0)")
        }
        val store = SqliteSmsStore(JdbcSqlDatabase(conn))
        assertEquals(1, store.blockedMessages(1).size)
        assertFalse(store.blockedMessages(1).single().unread)
        conn.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT dflt_value FROM pragma_table_info('blocked_sms') WHERE name = 'unread'")
                .use { result ->
                    assertTrue(result.next())
                    assertEquals("0", result.getString(1))
                }
            statement.execute(
                "INSERT INTO blocked_sms" +
                    " (subscription_id, sender, reference, body, received_at, generation)" +
                    " VALUES (1, '+101', 8, 'new', 10, 0)")
        }
        assertFalse(store.blockedMessages(1).single { it.message.reference == 8 }.unread)
    }

    @Test
    fun auditDecisionAppendsRows() {
        val store = store()
        val connection = connections.last()

        store.auditSmsDecision(SmsAuditEntry(
            messageId = "42", sender = "+100", decision = SmsDecision.BLOCKED,
            reason = "EXPLICIT_DENY", timestampMs = 99L))
        store.auditSmsDecision(SmsAuditEntry(
            messageId = "43", sender = "+200", decision = SmsDecision.ALLOWED,
            reason = "explicit_allow", timestampMs = 100L))

        assertEquals(2L, scalar(connection, "SELECT COUNT(*) FROM sms_audit"))
        assertEquals(
            1L,
            scalar(connection,
                "SELECT COUNT(*) FROM sms_audit WHERE decision = 'BLOCKED'"))
    }

    @Test
    fun keywordRulesReadsSeededRowsInOrder() {
        val store = store()
        assertTrue(store.keywordRules().isEmpty())

        // No writer method exists yet (config codec owns rules today);
        // seed via SQL to prove the query mapping and ordering.
        connections.last().createStatement().use { statement ->
            statement.execute(
                "INSERT INTO sms_keyword_rule (pattern, action) " +
                    "VALUES ('BANK', 'reject_to_folder'), ('555', 'silent_reject')")
        }

        assertEquals(
            listOf(
                SmsKeywordRule("555", "silent_reject"),
                SmsKeywordRule("BANK", "reject_to_folder"),
            ),
            store.keywordRules(),
        )
    }

    // ---- #609 ordering: blocked folder arrival-primary ----

    @Test
    fun blockedPerSubscriptionIsArrivalNewestAcrossBackwardWallJump() {
        val store = store()
        store.saveBlockedSms(message(reference = 1, receivedAt = 100L))
        store.saveBlockedSms(message(reference = 2, receivedAt = 50L)) // backward jump
        store.saveBlockedSms(message(reference = 3, receivedAt = 10L)) // backward again
        val ids = store.blockedMessages(1).map { it.id }
        assertEquals(listOf(3L, 2L, 1L), ids) // id DESC = arrival-newest first
        assertEquals(listOf(10L, 50L, 100L),
            store.blockedMessages(1).map { it.message.receivedAt })
    }

    @Test
    fun blockedFolderCapIsArrivalNewestNotWallNewestUnderBackwardDrift() {
        val store = store()
        val total = 520
        repeat(total) { i ->
            // wall drifts backwards as arrivals proceed: arrival-newest is the
            // highest ids, wall-newest would be the earliest insertions
            store.saveBlockedSms(
                message(reference = i, receivedAt = (1000 - i).toLong()))
        }
        val blocked = store.blockedMessages(1)
        assertEquals(500, blocked.size)
        val ids = blocked.map { it.id }.sorted()
        assertEquals(21L, ids.first())
        assertEquals(total.toLong(), ids.last())
    }

    // ---- #609 ordering: pending reassembly identity-key order ----

    @Test
    fun pendingReassemblyOrderIsIdentityKeyAcrossBackwardWallJump() {
        val connection = connection()
        connection.createStatement().use { it.execute(SmsSchema.CREATE_PENDING) }
        val database = JdbcSqlDatabase(connection)
        // M1 reference 10 first_received_at 1000; M2 reference 99 arrives later
        // stamped 500 (backward jump): identity-key order must win.
        database.execute(SmsSchema.PENDING_RECORD,
            listOf(1, "+A", 10, 0, 2, "a0", 1000L, 1000L, 0, 0L))
        database.execute(SmsSchema.PENDING_RECORD,
            listOf(1, "+A", 10, 1, 2, "a1", 1000L, 1001L, 0, 0L))
        database.execute(SmsSchema.PENDING_RECORD,
            listOf(1, "+A", 99, 0, 1, "b0", 500L, 500L, 0, 0L))
        val order = database.query(SmsSchema.SELECT_PENDING).map {
            Triple((it.getValue("reference") as Number).toLong(),
                (it.getValue("part_index") as Number).toLong(),
                (it.getValue("first_received_at") as Number).toLong())
        }
        assertEquals(listOf(
            Triple(10L, 0L, 1000L),
            Triple(10L, 1L, 1000L),
            Triple(99L, 0L, 500L)), order)
    }
}
