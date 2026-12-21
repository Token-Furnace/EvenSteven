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
import org.evensteven.phone.flightrecorder.FakeFlightPlatform
import org.evensteven.phone.flightrecorder.FlightRecorderHooks
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * PART C slice 1 (spec B.5): one record per DurableSmsDelivery exit, captured
 * through the recorder seam with the mode on.
 */
class DurableSmsDeliveryExitTableTest {

    private val identity = "wire-id-exit"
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

    private fun codes(root: File): List<String> {
        val dir = File(root, "flightrecorder")
        val files = dir.listFiles()?.filter { it.name.startsWith("fr-") }.orEmpty()
        return files.sortedBy { it.name }.flatMap { it.readLines() }
            .mapNotNull { l -> Regex("\"code\":\"([A-Z_0-9]+)\"").find(l)?.groupValues?.get(1) }
    }

    private fun delivery(
        roleHeld: () -> Boolean,
        gateway: SmsProviderGateway,
        journalDb: SqlDatabase,
        store: SmsStore,
    ): DurableSmsDelivery = DurableSmsDelivery(
        store, SqliteDeliveryJournal(journalDb), gateway, SmsRoleGate { roleHeld() },
        log = {},
        alertMode = InboundAlertMode.ALL,
    ) { AlertOutcome.Posted }

    @Test
    fun storedExit() {
        val root = File("/var/tmp/opencode/partC-deliv-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val gateway = FakeGateway().apply { insertResult = ProviderInsert.Inserted(42L) }
            val db = FakeJournalDb()
            val store = FakeStore()
            val d = delivery({ true }, gateway, db, store)
            d.deliver(complete)
            release()
            val cs = codes(root)
            assertEquals(true, cs.contains("JOURNAL_RESERVED"))
            assertEquals(true, cs.contains("APP_STORE_SAVED"))
            assertEquals(true, cs.contains("PROVIDER_INSERTED"))
            assertEquals(true, cs.contains("STORED"))
        } finally { try { release() } catch (_: Exception) {} }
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

    private class FakeJournalDb : SqlDatabase {
        private data class Row(var generation: Long, val wire: String, var attempted: Int, var providerId: Long?, var alertDecided: Int)
        private val rows = mutableListOf<Row>()
        private var nextGen = 1L
        var failBegin = false
        override fun execute(sql: String, args: List<Any?>): Int {
            val s = sql.trim()
            if (failBegin && s.startsWith("UPDATE sms_delivery_v1 SET attempted = 1")) return 0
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
                else -> error("unsupported SQL: $sql")
            }
        }
        override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> {
            val s = sql.trim()
            return when {
                s.startsWith("SELECT generation, received_at, attempted, provider_id") -> {
                    val wire = args[0] as String
                    val row = rows.single { it.wire == wire }
                    listOf(mapOf("generation" to row.generation, "received_at" to 1L, "attempted" to row.attempted, "provider_id" to row.providerId))
                }
                s.startsWith("SELECT alert_decided") -> {
                    val wire = args[0] as String
                    val row = rows.single { it.wire == wire }
                    listOf(mapOf("alert_decided" to row.alertDecided))
                }
                else -> error("unsupported SQL: $sql")
            }
        }
        override fun <T> transaction(block: () -> T): T = block()

        fun seed(wire: String, providerId: Long? = null, attempted: Int = 0) {
            val row = rows.find { it.wire == wire } ?: run { rows.add(Row(nextGen++, wire, attempted, providerId, 0)); return }
            row.providerId = providerId
            row.attempted = attempted
        }
    }

    private class FakeStore : SmsStore {
        override fun insert(message: StoredMessage): InsertResult = InsertResult.INSERTED
        override fun markRead(id: Long): Boolean = false
        override fun onAlert(id: Long, shownAt: Long) = Unit
        override fun unread(subscriptionId: Int?): List<StoredRow> = emptyList()
        override fun count(): Int = 0
        override fun recordCompleted(marker: CompletedMarker) = Unit
        override fun completedMarkers(since: Long): List<CompletedMarker> = emptyList()
        override fun findByProviderId(providerId: Long): StoredRow? = null
        override fun pruneCompleted(before: Long): Int = 0
        override fun saveAssembled(message: StoredMessage, marker: CompletedMarker): InsertResult = InsertResult.INSERTED
        override fun decideAlert(message: StoredMessage, shownAt: Long): Boolean = false
        override fun cancelAlert(message: StoredMessage): Boolean = false
        override fun saveBlockedSms(message: StoredMessage): InsertResult = InsertResult.DUPLICATE
        override fun blockedMessages(subscriptionId: Int): List<StoredRow> = emptyList()
        override fun keywordRules(): List<org.evensteven.smspersistence.SmsKeywordRule> = emptyList()
        override fun auditSmsDecision(entry: org.evensteven.smspersistence.SmsAuditEntry) = Unit
        override fun close() = Unit
    }

    @Test
    fun roleLostAtEntryExit() {
        val root = File("/var/tmp/opencode/partC-deliv2-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val d = delivery({ false }, FakeGateway(), FakeJournalDb(), FakeStore())
            d.deliver(complete)
            release()
            assertEquals(true, codes(root).contains("EXIT_ROLE_LOST"))
        } finally { try { release() } catch (_: Exception) {} }
    }

    @Test
    fun noWireIdentityExit() {
        val root = File("/var/tmp/opencode/partC-deliv3-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val c2 = IntakeOutcome.Complete(
                message = complete.message,
                contact = complete.contact,
                wireIdentity = null,
                alertAllowed = true,
            )
            val d = delivery({ true }, FakeGateway(), FakeJournalDb(), FakeStore())
            d.deliver(c2)
            release()
            assertEquals(true, codes(root).contains("EXIT_HELD_UNCERTAIN"))
        } finally { try { release() } catch (_: Exception) {} }
    }

    @Test
    fun journalDuplicateExit() {
        val root = File("/var/tmp/opencode/partC-deliv4-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val db = FakeJournalDb()
            db.seed(identity, providerId = 99L)
            val d = delivery({ true }, FakeGateway(), db, FakeStore())
            d.deliver(complete)
            release()
            assertEquals(true, codes(root).contains("EXIT_JOURNAL_DUPLICATE"))
        } finally { try { release() } catch (_: Exception) {} }
    }

    @Test
    fun providerRowExistsExit() {
        val root = File("/var/tmp/opencode/partC-deliv5-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val gateway = FakeGateway().apply { existingId = 99L }
            val d = delivery({ true }, gateway, FakeJournalDb(), FakeStore())
            d.deliver(complete)
            release()
            assertEquals(true, codes(root).contains("EXIT_PROVIDER_ROW_EXISTS"))
        } finally { try { release() } catch (_: Exception) {} }
    }

    @Test
    fun attemptRefusedExit() {
        val root = File("/var/tmp/opencode/partC-deliv6-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val db = FakeJournalDb()
            db.failBegin = true
            val d = delivery({ true }, FakeGateway(), db, FakeStore())
            d.deliver(complete)
            release()
            assertEquals(true, codes(root).contains("EXIT_ATTEMPT_REFUSED"))
        } finally { try { release() } catch (_: Exception) {} }
    }

    @Test
    fun providerInsertFailedExit() {
        val root = File("/var/tmp/opencode/partC-deliv7-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val gateway = FakeGateway().apply { insertResult = ProviderInsert.Failed("boom") }
            val d = delivery({ true }, gateway, FakeJournalDb(), FakeStore())
            d.deliver(complete)
            release()
            assertEquals(true, codes(root).contains("EXIT_PROVIDER_INSERT_FAILED"))
        } finally { try { release() } catch (_: Exception) {} }
    }

    @Test
    fun securityExceptionExit() {
        val root = File("/var/tmp/opencode/partC-deliv8-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val gateway = FakeGateway().apply { findException = SecurityException("no role") }
            val d = delivery({ true }, gateway, FakeJournalDb(), FakeStore())
            d.deliver(complete)
            release()
            assertEquals(true, codes(root).contains("EXIT_SECURITY_EXCEPTION"))
        } finally { try { release() } catch (_: Exception) {} }
    }

    @Test
    fun providerIdentityExit() {
        val root = File("/var/tmp/opencode/partC-deliv9-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val gateway = FakeGateway().apply { findException = ProviderIdentityException("ambiguous") }
            val d = delivery({ true }, gateway, FakeJournalDb(), FakeStore())
            d.deliver(complete)
            release()
            assertEquals(true, codes(root).contains("EXIT_PROVIDER_IDENTITY"))
        } finally { try { release() } catch (_: Exception) {} }
    }
}
