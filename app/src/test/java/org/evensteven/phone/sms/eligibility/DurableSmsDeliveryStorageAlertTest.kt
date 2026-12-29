package org.evensteven.phone.sms.eligibility

import org.evensteven.phone.flightrecorder.FakeFlightPlatform
import org.evensteven.phone.flightrecorder.FlightRecorderHooks
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder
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
import org.evensteven.smsprovider.ProviderInsert
import org.evensteven.smsprovider.SmsProviderGateway
import org.evensteven.smsprovider.SmsRoleGate
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** AUDIT Q9: a text that cannot be stored must alert the user, not only log. */
class DurableSmsDeliveryStorageAlertTest {

    private val complete = IntakeOutcome.Complete(
        message = AssembledMessage(
            key = MessageKey(1, "+15550001111", 7),
            body = "hello",
            partCount = 1,
            completedAt = 100L,
        ),
        contact = ContactResult.Found,
        wireIdentity = "wire-id-storage",
        alertAllowed = true,
    )

    private fun capture(root: File) {
        FakeFlightPlatform(root).let { fake ->
            FlightRecorderHooks.testPlatform = fake
            FlightRecorderHooks.start(android.content.ContextWrapper(null))
        }
        FlightSmsRxRecorder.monoClock = { 5_000_000L }
        FlightSmsRxRecorder.bindRxId("rx-test")
        FlightSmsRxRecorder.bindDeliverMono(5_000_000L)
    }

    private fun release() {
        FlightSmsRxRecorder.clearRxId()
        FlightSmsRxRecorder.clearDeliverMono()
        FlightRecorderHooks.stop()
        FlightRecorderHooks.testPlatform = null
        FlightSmsRxRecorder.monoClock = { android.os.SystemClock.elapsedRealtime() }
    }

    private class FakeGateway(var insertResult: ProviderInsert) : SmsProviderGateway {
        var insertException: RuntimeException? = null
        var findException: RuntimeException? = null
        var insertCalls = 0
        override fun insert(message: StoredMessage): ProviderInsert {
            insertCalls++
            insertException?.let { throw it }
            return insertResult
        }
        override fun findProviderId(message: StoredMessage): Long? {
            findException?.let { throw it }
            return null
        }
        override fun markRead(providerId: Long): Boolean = false
    }

    private class FakeJournalDb : SqlDatabase {
        private data class Row(var generation: Long, val wire: String, var attempted: Int, var providerId: Long?, var alertDecided: Int)
        private val rows = mutableListOf<Row>()
        private var nextGen = 1L
        var failReserve = false
        override fun execute(sql: String, args: List<Any?>): Int {
            val s = sql.trim()
            if (failReserve && s.startsWith("INSERT OR IGNORE")) throw RuntimeException("journal full")
            return when {
                s.startsWith("CREATE TABLE") -> 0
                s.startsWith("INSERT OR IGNORE") -> {
                    val wire = args[0] as String
                    if (rows.none { it.wire == wire }) { rows += Row(nextGen++, wire, 0, null, 0); 1 } else 0
                }
                s.startsWith("UPDATE sms_delivery_v1 SET attempted = 1") -> {
                    val wire = args[0] as String
                    val row = rows.find { it.wire == wire && it.attempted == 0 } ?: return 0
                    row.attempted = 1; 1
                }
                s.startsWith("UPDATE sms_delivery_v1 SET alert_decided = 1 WHERE wire_identity") -> {
                    val wire = args[0] as String
                    rows.find { it.wire == wire }?.let { it.alertDecided = 1 }; 1
                }
                s.startsWith("UPDATE sms_delivery_v1 SET provider_id") -> {
                    val providerId = (args[0] as Number).toLong()
                    val wire = args[1] as String
                    val row = rows.find { it.wire == wire && it.attempted == 1 && it.providerId == null } ?: return 0
                    row.providerId = providerId; row.alertDecided = 1; 1
                }
                else -> 0
            }
        }
        override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> {
            val s = sql.trim()
            return when {
                s.startsWith("SELECT generation, received_at, attempted, provider_id") -> {
                    val wire = args[0] as String
                    val row = rows.single { it.wire == wire }
                    listOf(mapOf("generation" to row.generation, "received_at" to 1L, "attempted" to row.attempted, "provider_id" to row.providerId, "alert_decided" to row.alertDecided))
                }
                s.startsWith("SELECT alert_decided") -> {
                    val wire = args[0] as String
                    val row = rows.single { it.wire == wire }
                    listOf(mapOf("alert_decided" to row.alertDecided))
                }
                else -> emptyList()
            }
        }
        override fun <T> transaction(block: () -> T): T = block()
    }

    private class FakeStore(
        private val save: (StoredMessage, CompletedMarker) -> InsertResult = { _, _ -> InsertResult.INSERTED },
    ) : SmsStore {
        /** Successful saveAssembled calls, in order: the kept copy a notice failure must not lose. */
        val saved = mutableListOf<StoredMessage>()

        override fun saveAssembled(message: StoredMessage, marker: CompletedMarker): InsertResult =
            save(message, marker).also { saved += message }
        override fun insert(message: StoredMessage): InsertResult = InsertResult.INSERTED
        override fun markRead(id: Long): Boolean = false
        override fun onAlert(id: Long, shownAt: Long) = Unit
        override fun unread(subscriptionId: Int?): List<StoredRow> = emptyList()
        override fun count(): Int = saved.size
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

    @Test
    fun providerInsertFailureAlertsUser() {
        val root = File("/var/tmp/opencode/storage-alert-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            var storageAlerted = 0
            val d = DurableSmsDelivery(
                FakeStore(),
                SqliteDeliveryJournal(FakeJournalDb()),
                FakeGateway(ProviderInsert.Failed("storage_full")),
                SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { storageAlerted++; AlertOutcome.Posted },
            ) { AlertOutcome.Posted }
            val r = d.deliver(complete)
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, r.status)
            assertEquals("user must be alerted when provider insert fails", 1, storageAlerted)
        } finally {
            release()
            root.deleteRecursively()
        }
    }

    @Test
    fun storeSaveFailureAlertsUser() {
        val root = File("/var/tmp/opencode/storage-alert-save-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            var storageAlerted = 0
            val d = DurableSmsDelivery(
                FakeStore { _, _ -> throw RuntimeException("disk full") },
                SqliteDeliveryJournal(FakeJournalDb()),
                FakeGateway(ProviderInsert.Failed("full")), // Android's store fails too (#1513)
                SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { storageAlerted++; AlertOutcome.Posted },
            ) { AlertOutcome.Posted }
            val r = d.deliver(complete)
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, r.status)
            assertEquals("user must be alerted when app store save fails", 1, storageAlerted)
        } finally {
            release()
            root.deleteRecursively()
        }
    }

    @Test
    fun providerInsertFailureNoticeThrows_keepsStoredText() {
        val root = File("/var/tmp/opencode/storage-alert-throws-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            var storageAlerted = 0
            val store = FakeStore()
            val d = DurableSmsDelivery(
                store,
                SqliteDeliveryJournal(FakeJournalDb()),
                FakeGateway(ProviderInsert.Failed("storage_full")),
                SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { storageAlerted++; throw RuntimeException("notice failed") },
            ) { AlertOutcome.Posted }
            // The notice failing must not escape deliver() and must not lose the
            // copy already saved in the app's own store.
            val r = d.deliver(complete)
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, r.status)
            assertEquals(1, storageAlerted)
            assertEquals(listOf("hello"), store.saved.map { it.body })
        } finally {
            release()
            root.deleteRecursively()
        }
    }

    @Test
    fun storeSaveFailureNoticeThrows_doesNotEscape() {
        val root = File("/var/tmp/opencode/storage-alert-save-throws-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            var storageAlerted = 0
            val d = DurableSmsDelivery(
                FakeStore { _, _ -> throw RuntimeException("disk full") },
                SqliteDeliveryJournal(FakeJournalDb()),
                FakeGateway(ProviderInsert.Failed("full")), // Android's store fails too (#1513)
                SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { storageAlerted++; throw RuntimeException("notice failed") },
            ) { AlertOutcome.Posted }
            val r = d.deliver(complete)
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, r.status)
            assertEquals(1, storageAlerted)
        } finally {
            release()
            root.deleteRecursively()
        }
    }

    @Test
    fun providerInsertExceptionAlertsAndKeepsStoredText() {
        val root = File("/var/tmp/opencode/storage-alert-insert-throws-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val reasons = mutableListOf<String>()
            val store = FakeStore()
            val gateway = FakeGateway(ProviderInsert.Inserted(1L)).apply {
                insertException = RuntimeException("provider blew up")
            }
            val d = DurableSmsDelivery(
                store,
                SqliteDeliveryJournal(FakeJournalDb()),
                gateway,
                SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { reasons += it; AlertOutcome.Posted },
            ) { AlertOutcome.Posted }
            val r = d.deliver(complete)
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, r.status)
            assertEquals(listOf("provider_insert_exception"), reasons)
            assertEquals(listOf("hello"), store.saved.map { it.body })
        } finally {
            release()
            root.deleteRecursively()
        }
    }

    @Test
    fun findProviderExceptionAlertsAndKeepsStoredText() {
        val root = File("/var/tmp/opencode/storage-alert-find-throws-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val reasons = mutableListOf<String>()
            val store = FakeStore()
            val gateway = FakeGateway(ProviderInsert.Inserted(1L)).apply {
                findException = RuntimeException("provider blew up")
            }
            val d = DurableSmsDelivery(
                store,
                SqliteDeliveryJournal(FakeJournalDb()),
                gateway,
                SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { reasons += it; AlertOutcome.Posted },
            ) { AlertOutcome.Posted }
            val r = d.deliver(complete)
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, r.status)
            assertEquals(listOf("find_provider_failed"), reasons)
            assertEquals(listOf("hello"), store.saved.map { it.body })
        } finally {
            release()
            root.deleteRecursively()
        }
    }

    @Test
    fun noWireIdentityHelUncertainStillAlerts() {
        val root = File("/var/tmp/opencode/storage-alert-nowire-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            var storageAlerted = 0
            val d = DurableSmsDelivery(
                FakeStore(),
                SqliteDeliveryJournal(FakeJournalDb()),
                FakeGateway(ProviderInsert.Inserted(1L)),
                SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { storageAlerted++; AlertOutcome.Posted },
            ) { AlertOutcome.Posted }
            val c2 = IntakeOutcome.Complete(
                message = complete.message,
                contact = complete.contact,
                wireIdentity = null,
                alertAllowed = true,
            )
            val r = d.deliver(c2)
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, r.status)
            assertEquals("no-copy text must still be announced", 1, storageAlerted)
        } finally {
            release()
            root.deleteRecursively()
        }
    }

    @Test
    fun journalReserveFailureAlertsWithTextCarryingReason() {
        val root = File("/var/tmp/opencode/storage-alert-reserve-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val reasons = mutableListOf<String>()
            val store = FakeStore()
            val db = FakeJournalDb().apply { failReserve = true }
            val d = DurableSmsDelivery(
                store,
                SqliteDeliveryJournal(db),
                FakeGateway(ProviderInsert.Inserted(1L)),
                SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { reasons += it; AlertOutcome.Posted },
            ) { AlertOutcome.Posted }
            val r = d.deliver(complete)
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, r.status)
            // #1513 item 2: the provider write was tried although the journal threw;
            // the provider took the text, so no loss notice is needed.
            assertEquals(emptyList<String>(), reasons)
            assertEquals(emptyList<String>(), store.saved.map { it.body })
        } finally {
            release()
            root.deleteRecursively()
        }
    }

    @Test
    fun duplicateProviderInsertStaysQuiet() {
        val root = File("/var/tmp/opencode/storage-alert-duplicate-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val reasons = mutableListOf<String>()
            val store = FakeStore()
            val d = DurableSmsDelivery(
                store,
                SqliteDeliveryJournal(FakeJournalDb()),
                FakeGateway(ProviderInsert.Duplicate),
                SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { reasons += it; AlertOutcome.Posted },
            ) { AlertOutcome.Posted }
            val r = d.deliver(complete)
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, r.status)
            // Already in the shared list: no storage-failure notice (duplicates stay quiet).
            assertEquals(emptyList<String>(), reasons)
            assertEquals(listOf("hello"), store.saved.map { it.body })
        } finally {
            release()
            root.deleteRecursively()
        }
    }

    @Test
    fun roleLostAfterStoreSaveKeepsTextAndRedeliveryAlertsNotTwice() {
        val root = File("/var/tmp/opencode/storage-alert-rolelost-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val db = FakeJournalDb()
            val journal = SqliteDeliveryJournal(db)
            val store = FakeStore()
            val gateway = FakeGateway(ProviderInsert.Inserted(7L))
            val storageReasons = mutableListOf<String>()
            var gateCalls = 0
            // Held at entry, lost at the pre-find check right after the store save.
            val flippingGate = SmsRoleGate { gateCalls++; gateCalls <= 1 }
            val first = DurableSmsDelivery(
                store, journal, gateway, flippingGate,
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { storageReasons += it; AlertOutcome.Posted },
            ) { AlertOutcome.Posted }
            val r1 = first.deliver(complete)
            assertEquals(DeliveryStatus.ROLE_LOST, r1.status)
            assertEquals(listOf("hello"), store.saved.map { it.body })
            assertEquals(0, gateway.insertCalls)
            // The role-lost journal record suppresses any later alert for this text.
            val decided = db.query(
                "SELECT alert_decided FROM sms_delivery_v1 WHERE wire_identity = ?",
                listOf("wire-id-storage"),
            ).single().getValue("alert_decided")
            assertEquals(1, (decided as Number).toInt())

            var savedAlertCalls = 0
            val second = DurableSmsDelivery(
                store, journal, gateway, SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { storageReasons += it; AlertOutcome.Posted },
            ) { savedAlertCalls++; AlertOutcome.Posted }
            val r2 = second.deliver(complete)
            assertEquals(DeliveryStatus.STORED, r2.status)
            assertEquals(1, gateway.insertCalls)
            assertEquals("redelivery after role loss must not alert twice", 0, savedAlertCalls)
            assertEquals(emptyList<String>(), storageReasons)
        } finally {
            release()
            root.deleteRecursively()
        }
    }

    @Test
    fun insertFailureRedeliveryDoesNotNoticeTwice() {
        val root = File("/var/tmp/opencode/storage-alert-redeliver-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val db = FakeJournalDb()
            val journal = SqliteDeliveryJournal(db)
            val store = FakeStore()
            val gateway = FakeGateway(ProviderInsert.Failed("storage_full"))
            val reasons = mutableListOf<String>()
            fun delivery() = DurableSmsDelivery(
                store, journal, gateway, SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { reasons += it; AlertOutcome.Posted },
            ) { AlertOutcome.Posted }
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, delivery().deliver(complete).status)
            assertEquals(1, reasons.size)
            // Platform redelivery of the same wire identity after the begun
            // attempt: the user was already told, so no second notice.
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, delivery().deliver(complete).status)
            assertEquals(listOf("storage_full"), reasons)
        } finally {
            release()
            root.deleteRecursively()
        }
    }

    @Test
    fun redeliveryAfterKilledBeforeNoticeStillAlerts() {
        val root = File("/var/tmp/opencode/storage-alert-killed-before-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val journal = SqliteDeliveryJournal(FakeJournalDb())
            val store = FakeStore()
            val gateway = FakeGateway(ProviderInsert.Failed("storage_full"))
            var notices = 0
            // First delivery: the notice itself throws (process died mid-notice
            // is equivalent): nothing was announced, so nothing may be assumed.
            var d = DurableSmsDelivery(
                store, journal, gateway, SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { notices++; throw RuntimeException("notice died") },
            ) { AlertOutcome.Posted }
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, d.deliver(complete).status)
            // Redelivery: must tell the user again, not stay quiet on assumption.
            d = DurableSmsDelivery(
                store, journal, gateway, SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { notices++; AlertOutcome.Posted },
            ) { AlertOutcome.Posted }
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, d.deliver(complete).status)
            assertEquals(2, notices)
        } finally {
            release()
            root.deleteRecursively()
        }
    }

    @Test
    fun killBetweenReserveAndSaveRedeliveryStoresOnce() {
        val root = File("/var/tmp/opencode/storage-alert-kill-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val db = FakeJournalDb()
            val journal = SqliteDeliveryJournal(db)
            // Simulate the kill window: the journal reservation committed,
            // then the process died before the store save.
            journal.reserve("wire-id-storage", 100L)
            val store = FakeStore()
            val gateway = FakeGateway(ProviderInsert.Inserted(9L))
            val d = DurableSmsDelivery(
                store, journal, gateway, SmsRoleGate { true },
                log = {},
                alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { AlertOutcome.Posted },
            ) { AlertOutcome.Posted }
            val r = d.deliver(complete)
            assertEquals(DeliveryStatus.STORED, r.status)
            assertEquals(listOf("hello"), store.saved.map { it.body })
            assertEquals(1, gateway.insertCalls)
        } finally {
            release()
            root.deleteRecursively()
        }
    }
}
