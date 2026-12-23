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
        override fun insert(message: StoredMessage): ProviderInsert = insertResult
        override fun findProviderId(message: StoredMessage): Long? = null
        override fun markRead(providerId: Long): Boolean = false
    }

    private class FakeJournalDb : SqlDatabase {
        private data class Row(var generation: Long, val wire: String, var attempted: Int, var providerId: Long?, var alertDecided: Int)
        private val rows = mutableListOf<Row>()
        private var nextGen = 1L
        override fun execute(sql: String, args: List<Any?>): Int {
            val s = sql.trim()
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
                    listOf(mapOf("generation" to row.generation, "received_at" to 1L, "attempted" to row.attempted, "provider_id" to row.providerId))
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
        override fun saveAssembled(message: StoredMessage, completed: CompletedMarker): InsertResult = save(message, completed)
        override fun latestStoredRow(sender: String, reference: Int): StoredRow? = null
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
                FakeGateway(ProviderInsert.Inserted(1L)),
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
}
