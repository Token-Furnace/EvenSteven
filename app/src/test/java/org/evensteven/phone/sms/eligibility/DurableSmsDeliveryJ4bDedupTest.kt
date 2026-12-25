package org.evensteven.phone.sms.eligibility

import org.evensteven.smspersistence.CompletedMarker
import org.evensteven.smspersistence.InsertResult
import org.evensteven.smspersistence.SqlDatabase
import org.evensteven.smspersistence.SmsStore
import org.evensteven.smspersistence.StoredMessage
import org.evensteven.smspersistence.StoredRow
import org.evensteven.smsinbound.AssembledMessage
import org.evensteven.smsinbound.InboundAlertMode
import org.evensteven.smsinbound.MessageKey
import org.evensteven.smsprovider.ContactResult
import org.evensteven.smsprovider.ProviderIdentityException
import org.evensteven.smsprovider.ProviderInsert
import org.evensteven.smsprovider.SmsProviderGateway
import org.evensteven.smsprovider.SmsRoleGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J4b dedup / persist-before-ack pins for the carrier-SMS durable
 * delivery seam (DurableSmsDelivery + SqliteDeliveryJournal):
 *
 *  - a repeat delivery after the journal commit acks as DUPLICATE
 *    with no second store, provider insert or alert;
 *  - a lost acknowledgement after the provider insert committed
 *    (attempt claimed, row present, receipt never returned) dedups
 *    on redelivery — including from a fresh delivery instance over
 *    the same journal/store, i.e. after a restart;
 *  - identical bodies under different wire identities are two
 *    messages (never dedup by text alone), and the same body on a
 *    different subscription is likewise stored separately.
 *
 * Scoping note: this seam receives an opaque wireIdentity. The
 * production caller (SmsCompleteMessageIntake.wireIdentity) hashes
 * the subscription id together with the raw PDUs, so the identity
 * delivered here is already subscription-scoped; the different-
 * subscription case therefore arrives with a different identity.
 * The provider-scoped (voip.ms id) cases live in the relay suite.
 */
class DurableSmsDeliveryJ4bDedupTest {

    /** Store fake with the real dedup key of SqliteSmsStore. */
    private class CountingStore : SmsStore {
        val rows = linkedMapOf<List<Any>, StoredMessage>()
        var saveCalls = 0

        override fun saveAssembled(message: StoredMessage, marker: CompletedMarker): InsertResult {
            saveCalls++
            val key = listOf(message.subscriptionId, message.sender, message.reference, message.generation)
            if (key in rows) return InsertResult.DUPLICATE
            rows[key] = message
            return InsertResult.INSERTED
        }

        override fun insert(message: StoredMessage): InsertResult = saveAssembled(
            message, CompletedMarker(message.subscriptionId, message.sender, message.reference, message.generation, message.receivedAt)
        )

        override fun markRead(id: Long): Boolean = false
        override fun onAlert(id: Long, shownAt: Long) = Unit
        override fun unread(subscriptionId: Int?): List<StoredRow> = emptyList()
        override fun count(): Int = rows.size
        override fun recordCompleted(marker: CompletedMarker) = Unit
        override fun completedMarkers(since: Long): List<CompletedMarker> = emptyList()
        override fun findByProviderId(providerId: Long): StoredRow? = null
        override fun pruneCompleted(before: Long): Int = 0
        override fun decideAlert(message: StoredMessage, shownAt: Long): Boolean = false
        override fun cancelAlert(message: StoredMessage): Boolean = false
        override fun saveBlockedSms(message: StoredMessage): InsertResult = InsertResult.DUPLICATE
        override fun blockedMessages(subscriptionId: Int): List<StoredRow> = emptyList()
        override fun keywordRules(): List<org.evensteven.smspersistence.SmsKeywordRule> = emptyList()
        override fun auditSmsDecision(entry: org.evensteven.smspersistence.SmsAuditEntry) = Unit
        override fun close() = Unit
    }

    private class FakeGateway : SmsProviderGateway {
        var insertCount = 0
        var nextId = 42L

        /** Provider rows committed so far, keyed by the exact stored tuple. */
        private val committed = mutableMapOf<List<Any?>, Long>()

        /** When set, insert commits its row then throws this (lost ACK). */
        var throwAfterCommit: RuntimeException? = null

        private fun key(message: StoredMessage) = listOf<Any?>(
            message.subscriptionId, message.sender, message.reference,
            message.body, message.receivedAt, message.generation,
        )

        override fun insert(message: StoredMessage): ProviderInsert {
            insertCount++
            val id = nextId++
            committed[key(message)] = id
            throwAfterCommit?.let { throw it }
            return ProviderInsert.Inserted(id)
        }

        override fun findProviderId(message: StoredMessage): Long? = committed[key(message)]
        override fun markRead(providerId: Long): Boolean = false
    }

    private fun complete(
        wireIdentity: String,
        subscriptionId: Int = 1,
        body: String = "hello",
        completedAt: Long = 100L,
    ) = IntakeOutcome.Complete(
        message = AssembledMessage(
            key = MessageKey(subscriptionId, "+15550001111", 7),
            body = body,
            partCount = 1,
            completedAt = completedAt,
        ),
        contact = ContactResult.Found,
        wireIdentity = wireIdentity,
        alertAllowed = true,
    )

    private fun delivery(
        db: FakeSqlDatabase,
        store: CountingStore,
        gateway: FakeGateway,
        alerts: MutableList<String>,
    ): DurableSmsDelivery = DurableSmsDelivery(
        store,
        SqliteDeliveryJournal(db),
        gateway,
        SmsRoleGate { true },
        alertMode = InboundAlertMode.ALL,
        postSavedAlert = { identity -> alerts += identity; AlertOutcome.Posted },
    )

    // Persist-before-ack + repeat after commit: the second delivery
    // of the same wire identity acks DUPLICATE without touching the
    // store, the provider or the alert again.
    @Test
    fun repeatAfterCommitAcksWithoutSecondStoreInsertOrAlert() {
        val db = FakeSqlDatabase()
        val store = CountingStore()
        val gateway = FakeGateway()
        val alerts = mutableListOf<String>()
        val delivery = delivery(db, store, gateway, alerts)
        val message = complete("wire-1")

        val first = delivery.deliver(message)
        assertEquals(DeliveryStatus.STORED, first.status)
        assertTrue(first.alerted)

        val second = delivery.deliver(message)

        assertEquals(DeliveryStatus.DUPLICATE, second.status)
        assertFalse(second.alerted)
        assertEquals(1, store.rows.size)
        assertEquals(1, store.saveCalls)
        assertEquals(1, gateway.insertCount)
        assertEquals(listOf("wire-1"), alerts)
    }

    // Lost ACK: the attempt was claimed and the provider row committed,
    // but the acknowledgement never came back (here the insert throws
    // ProviderIdentityException after committing, so the first pass
    // ends HELD_UNCERTAIN). Redelivery — from a fresh instance over
    // the same journal and store, as after a restart — adopts the
    // committed row: one store row, one insert, one alert in total.
    @Test
    fun lostAckAfterProviderCommitDedupsOnRedeliveryAfterRestart() {
        val db = FakeSqlDatabase()
        val store = CountingStore()
        val gateway = FakeGateway().apply {
            throwAfterCommit = ProviderIdentityException("ambiguous")
        }
        val alerts = mutableListOf<String>()
        val message = complete("wire-lost-ack")

        val first = delivery(db, store, gateway, alerts).deliver(message)
        assertEquals(DeliveryStatus.HELD_UNCERTAIN, first.status)
        assertTrue(alerts.isEmpty())
        assertEquals(1, gateway.insertCount)

        gateway.throwAfterCommit = null
        val restarted = delivery(db, store, gateway, alerts)
        val second = restarted.deliver(message)

        assertEquals(DeliveryStatus.STORED, second.status)
        assertEquals("still exactly one provider insert", 1, gateway.insertCount)
        assertEquals(1, store.rows.size)
        assertEquals(listOf("wire-lost-ack"), alerts)

        // And a further repeat after that commit is a plain duplicate.
        val third = restarted.deliver(message)
        assertEquals(DeliveryStatus.DUPLICATE, third.status)
        assertEquals(listOf("wire-lost-ack"), alerts)
        assertEquals(1, gateway.insertCount)
    }

    // Steve case 3, carrier seam: identical body under a different
    // wire identity is a legitimate new message — stored and
    // alerted again. Never dedup by text alone.
    @Test
    fun sameBodyDifferentWireIdentityIsStoredAndAlertedTwice() {
        val db = FakeSqlDatabase()
        val store = CountingStore()
        val gateway = FakeGateway()
        val alerts = mutableListOf<String>()
        val delivery = delivery(db, store, gateway, alerts)

        val first = delivery.deliver(complete("wire-a", body = "identical", completedAt = 100L))
        val second = delivery.deliver(complete("wire-b", body = "identical", completedAt = 200L))

        assertEquals(DeliveryStatus.STORED, first.status)
        assertEquals(DeliveryStatus.STORED, second.status)
        assertEquals(2, store.rows.size)
        assertEquals(2, gateway.insertCount)
        assertEquals(listOf("wire-a", "wire-b"), alerts)
    }

    // Steve case 4, carrier seam: the same sender/reference/body on a
    // different subscription arrives with a subscription-scoped
    // identity and is not a duplicate of the first line's message.
    @Test
    fun sameBodyOnDifferentSubscriptionIsNotADuplicate() {
        val db = FakeSqlDatabase()
        val store = CountingStore()
        val gateway = FakeGateway()
        val alerts = mutableListOf<String>()
        val delivery = delivery(db, store, gateway, alerts)

        val first = delivery.deliver(complete("wire-sub-1", subscriptionId = 1))
        val second = delivery.deliver(complete("wire-sub-2", subscriptionId = 2, completedAt = 200L))

        assertEquals(DeliveryStatus.STORED, first.status)
        assertEquals(DeliveryStatus.STORED, second.status)
        assertEquals(2, store.rows.size)
        assertEquals(listOf("wire-sub-1", "wire-sub-2"), alerts)
    }

    /** Minimal in-memory SqlDatabase sufficient for SqliteDeliveryJournal. */
    private class FakeSqlDatabase : SqlDatabase {
        private data class Row(
            var generation: Long,
            val wireIdentity: String,
            val receivedAt: Long,
            var attempted: Int,
            var providerId: Long?,
            var alertDecided: Int,
        )

        private val rows = mutableListOf<Row>()
        private var nextGen = 1L

        override fun execute(sql: String, args: List<Any?>): Int {
            val s = sql.trim()
            return when {
                s.startsWith("CREATE TABLE") -> 0
                s.startsWith("INSERT OR IGNORE") -> {
                    val wire = args[0] as String
                    val receivedAt = (args[1] as Number).toLong()
                    if (rows.none { it.wireIdentity == wire }) {
                        val maxReceived = rows.maxOfOrNull { it.receivedAt } ?: 0L
                        rows += Row(nextGen++, wire, maxOf(receivedAt, maxReceived + 1), 0, null, 0)
                        1
                    } else 0
                }

                s.startsWith("UPDATE sms_delivery_v1 SET attempted = 1") -> {
                    val wire = args[0] as String
                    val row = rows.find { it.wireIdentity == wire && it.attempted == 0 } ?: return 0
                    row.attempted = 1; 1
                }

                s.startsWith("UPDATE sms_delivery_v1 SET alert_decided = 1 WHERE wire_identity") -> {
                    val wire = args[0] as String
                    val row = rows.find { it.wireIdentity == wire } ?: return 0
                    row.alertDecided = 1; 1
                }

                s.startsWith("UPDATE sms_delivery_v1 SET provider_id") -> {
                    val providerId = (args[0] as Number).toLong()
                    val wire = args[1] as String
                    val row = rows.find { it.wireIdentity == wire && it.attempted == 1 && it.providerId == null } ?: return 0
                    row.providerId = providerId; row.alertDecided = 1; 1
                }

                else -> error("unsupported SQL: $sql")
            }
        }

        override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> {
            val s = sql.trim()
            return when {
                s.startsWith("SELECT generation, received_at, attempted, provider_id") -> {
                    val wire = args[0] as String
                    val row = rows.single { it.wireIdentity == wire }
                    listOf(mapOf("generation" to row.generation, "received_at" to row.receivedAt, "attempted" to row.attempted, "provider_id" to row.providerId))
                }

                s.startsWith("SELECT alert_decided") -> {
                    val wire = args[0] as String
                    val row = rows.single { it.wireIdentity == wire }
                    listOf(mapOf("alert_decided" to row.alertDecided))
                }

                else -> error("unsupported SQL: $sql")
            }
        }

        override fun <T> transaction(block: () -> T): T = block()
    }
}
