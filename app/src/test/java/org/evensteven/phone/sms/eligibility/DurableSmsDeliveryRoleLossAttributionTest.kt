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

class DurableSmsDeliveryRoleLossAttributionTest {
    private val logs = mutableListOf<String>()
    private val identity = "wire-id-1"
    private val complete = IntakeOutcome.Complete(
        message = AssembledMessage(
            key = MessageKey(1, "+15550001111", 7),
            body = "hello",
            partCount = 1,
            completedAt = 100L,
        ),
        contact = ContactResult.Found,
        wireIdentity = identity,
        alertAllowed = true,
    )

    @Test
    fun roleLostSkipLogsExactlyOneCategoryLineNoPayload() {
        val delivery = delivery(roleHeld = { false })
        val result = delivery.deliver(complete)

        assertEquals(DeliveryStatus.ROLE_LOST, result.status)
        assertEquals(listOf("ROLE_LOST category=delivery"), logs)
        assertNoSensitiveContent(logs)
    }

    @Test
    fun happyPathLogsNothingNew() {
        val gateway = FakeGateway().apply { insertResult = ProviderInsert.Inserted(42L) }
        val delivery = delivery(roleHeld = { true }, gateway = gateway)
        val result = delivery.deliver(complete)

        assertEquals(DeliveryStatus.STORED, result.status)
        assertTrue("happy path must not log", logs.isEmpty())
    }

    @Test
    fun gateExceptionOnRoleCheckLogsGateExceptionCategoryOnly() {
        val delivery = delivery(roleHeld = { throw SecurityException("secret-5551234 body=hello") })
        val result = delivery.deliver(complete)

        assertEquals(DeliveryStatus.ROLE_LOST, result.status)
        assertEquals(listOf("GATE_EXCEPTION category=delivery gate=SecurityException"), logs)
        assertNoSensitiveContent(logs)
    }

    @Test
    fun securityExceptionFromGatewayLogsGateExceptionCategoryOnly() {
        val gateway = FakeGateway().apply { findException = SecurityException("secret-pii") }
        val delivery = delivery(roleHeld = { true }, gateway = gateway)
        val result = delivery.deliver(complete)

        assertEquals(DeliveryStatus.ROLE_LOST, result.status)
        assertEquals(listOf("GATE_EXCEPTION category=delivery gate=SecurityException"), logs)
        assertNoSensitiveContent(logs)
    }

    @Test
    fun providerIdentityExceptionLogsGateExceptionCategoryOnlyAndReturnsUncertain() {
        val gateway = FakeGateway().apply { findException = ProviderIdentityException("ambiguous rows for +1555") }
        val delivery = delivery(roleHeld = { true }, gateway = gateway)
        val result = delivery.deliver(complete)

        // identity exception collapses to null verifiedId -> HELD_UNCERTAIN per existing behavior
        assertEquals(DeliveryStatus.HELD_UNCERTAIN, result.status)
        // Plus the always-logged storage-failure category (#1098/#1298): the
        // reason category survives even with flight recording off.
        assertEquals(
            listOf(
                "GATE_EXCEPTION category=delivery gate=ProviderIdentityException",
                "STORAGE_FAILURE category=no_provider_row",
            ),
            logs,
        )
        assertNoSensitiveContent(logs)
    }

    @Test
    fun existingProviderIdOnInitialAttemptHeldUncertainAndDoesNotLog() {
        // Designed semantics (DurableSmsDelivery.deliver): on the initial
        // attempt an already-existing provider row is "not ours to adopt",
        // so verifiedId stays null -> HELD_UNCERTAIN (DUPLICATE is reserved
        // for journal-receipt/acknowledge paths). The no-log property under
        // test is unchanged.
        val gateway = FakeGateway().apply { existingId = 99L }
        val delivery = delivery(roleHeld = { true }, gateway = gateway)
        val result = delivery.deliver(complete)

        assertEquals(DeliveryStatus.HELD_UNCERTAIN, result.status)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun throwingLoggerDoesNotEscapeAndReturnsSameStatusAsNonThrowingLogger() {
        val expected = delivery(roleHeld = { false }).deliver(complete).status
        val result = delivery(
            roleHeld = { false },
            log = { throw IllegalStateException("logger failed") },
        ).deliver(complete)

        assertEquals(expected, result.status)
        assertEquals(DeliveryStatus.ROLE_LOST, result.status)
    }

    @Test
    fun throwingLoggerDuringGateExceptionDoesNotEscape() {
        val result = delivery(
            roleHeld = { throw SecurityException("secret-5551234") },
            log = { throw IllegalStateException("logger failed") },
        ).deliver(complete)

        assertEquals(DeliveryStatus.ROLE_LOST, result.status)
    }

    @Test
    fun alertPostFailureLogsCategoryAndStillStores() {
        // J4 (S27): postSavedAlert throwing must record its category
        // instead of silently returning STORED with alerted=false and no
        // trace that the user-facing alert was lost.
        val gateway = FakeGateway().apply { insertResult = ProviderInsert.Inserted(42L) }
        val delivery = delivery(
            roleHeld = { true },
            gateway = gateway,
            postSavedAlert = { throw IllegalStateException("secret-alert-body-5551234") },
        )
        val result = delivery.deliver(complete)

        assertEquals(DeliveryStatus.STORED, result.status)
        assertFalse("a failed alert post must not report alerted", result.alerted)
        assertEquals(
            listOf("ALERT_FAILED category=delivery error=IllegalStateException"),
            logs,
        )
        assertNoSensitiveContent(logs)
    }

    @Test
    fun storeFailureIsLoggedWithTheRecorderOff() {
        val delivery = delivery(
            roleHeld = { true },
            saveAssembled = { throw IllegalStateException("secret-body-5551234") },
        )
        assertEquals(DeliveryStatus.HELD_UNCERTAIN, delivery.deliver(complete).status)
        assertEquals(
            listOf(
                "DELIVERY_EXCEPTION category=store.saveAssembled error=IllegalStateException",
                "STORAGE_FAILURE category=store_save_failed",
            ),
            logs,
        )
        assertNoSensitiveContent(logs)
    }

    @Test
    fun alertPostFailureWithThrowingLoggerStillStores() {
        val gateway = FakeGateway().apply { insertResult = ProviderInsert.Inserted(42L) }
        val delivery = delivery(
            roleHeld = { true },
            gateway = gateway,
            log = { throw IllegalStateException("logger failed") },
            postSavedAlert = { throw IllegalStateException("alert boom") },
        )
        val result = delivery.deliver(complete)

        assertEquals(DeliveryStatus.STORED, result.status)
        assertFalse(result.alerted)
    }

    private fun delivery(
        roleHeld: () -> Boolean,
        gateway: FakeGateway = FakeGateway(),
        log: (String) -> Unit = { logs += it },
        saveAssembled: () -> InsertResult = { InsertResult.INSERTED },
        postSavedAlert: (String) -> AlertOutcome = { AlertOutcome.Suppressed("test") },
    ): DurableSmsDelivery {
        val db = FakeSqlDatabase()
        val store = object : SmsStore {
            override fun insert(message: StoredMessage): InsertResult = InsertResult.INSERTED
            override fun markRead(id: Long): Boolean = false
            override fun onAlert(id: Long, shownAt: Long) = Unit
            override fun unread(subscriptionId: Int?): List<StoredRow> = emptyList()
            override fun count(): Int = 0
            override fun recordCompleted(marker: CompletedMarker) = Unit
            override fun completedMarkers(since: Long): List<CompletedMarker> = emptyList()
            override fun findByProviderId(providerId: Long): StoredRow? = null
            override fun pruneCompleted(before: Long): Int = 0
            override fun saveAssembled(message: StoredMessage, marker: CompletedMarker): InsertResult =
                saveAssembled()
            override fun decideAlert(message: StoredMessage, shownAt: Long): Boolean = false
            override fun cancelAlert(message: StoredMessage): Boolean = false
            override fun saveBlockedSms(message: StoredMessage): InsertResult =
                InsertResult.DUPLICATE
            override fun blockedMessages(subscriptionId: Int): List<StoredRow> = emptyList()
            override fun keywordRules(): List<org.evensteven.smspersistence.SmsKeywordRule> =
                emptyList()
            override fun auditSmsDecision(
                entry: org.evensteven.smspersistence.SmsAuditEntry,
            ) = Unit
            override fun close() = Unit
        }
        val journal = SqliteDeliveryJournal(db)
        val role = SmsRoleGate { roleHeld() }
        return DurableSmsDelivery(
            store, journal, gateway, role, log = log,
            alertMode = InboundAlertMode.SAVED_SENDERS_ONLY,
            postSavedAlert = postSavedAlert,
        )
    }

    private fun assertNoSensitiveContent(lines: List<String>) {
        val joined = lines.joinToString("\n")
        listOf("+1555", "5551234", "hello", "secret", "body=", "number=").forEach { sentinel ->
            assertFalse("log leaked sentinel '$sentinel': $joined", joined.contains(sentinel))
        }
    }

    private class FakeGateway : SmsProviderGateway {
        var existingId: Long? = null
        var findException: RuntimeException? = null
        var insertResult: ProviderInsert = ProviderInsert.Failed("not configured")
        override fun insert(message: StoredMessage): ProviderInsert = insertResult
        override fun findProviderId(message: StoredMessage): Long? {
            findException?.let { throw it }
            return existingId
        }
        override fun markRead(providerId: Long): Boolean = false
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
                s.startsWith("INSERT OR REPLACE INTO sms_provider_retry_v1") -> 1
                s.startsWith("DELETE FROM sms_provider_retry_v1") -> 1
                s.startsWith("INSERT OR REPLACE INTO sms_stored_v1") -> 1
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
                s.startsWith("SELECT h.id AS id FROM held_text h") -> emptyList() // no text is held here
                else -> error("unsupported SQL: $sql")
            }
        }

        override fun <T> transaction(block: () -> T): T = block()
    }
}
