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
import org.evensteven.smsprovider.ProviderInsert
import org.evensteven.smsprovider.SmsProviderGateway
import org.evensteven.smsprovider.SmsRoleGate
import org.evensteven.phone.flightrecorder.FakeFlightPlatform
import org.evensteven.phone.flightrecorder.FlightRecorderHooks
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** #1513 items 2 and 5: database failure must not gate Android's store. */
class DurableSmsDelivery1513Test {

    private val identity = "wire-id-1513"
    private val complete = IntakeOutcome.Complete(
        message = AssembledMessage(
            key = MessageKey(1, "+15550001111", 7),
            body = "hello1513",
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

    private class FakeGateway(var insertResult: ProviderInsert) : SmsProviderGateway {
        var insertCalls = 0
        var lastMessage: StoredMessage? = null
        override fun insert(message: StoredMessage): ProviderInsert {
            insertCalls++
            lastMessage = message
            return insertResult
        }
        override fun findProviderId(message: StoredMessage): Long? = null
        override fun markRead(providerId: Long): Boolean = false
    }

    private class FakeRetryDb : SqlDatabase {
        val retryRows = mutableMapOf<String, Map<String, Any?>>()
        var failReserve = false
        var throwBegin = false
        override fun execute(sql: String, args: List<Any?>): Int {
            val s = sql.trim()
            if (failReserve && s.startsWith("INSERT OR IGNORE")) throw RuntimeException("journal full")
            if (throwBegin && s.startsWith("UPDATE sms_delivery_v1 SET attempted = 1")) throw RuntimeException("journal down")
            return when {
                s.startsWith("CREATE TABLE") -> 0
                s.startsWith("INSERT OR IGNORE") -> 1
                s.startsWith("UPDATE sms_delivery_v1 SET attempted = 1") -> 1
                s.startsWith("UPDATE sms_delivery_v1 SET alert_decided = 1 WHERE wire_identity") -> 1
                s.startsWith("UPDATE sms_delivery_v1 SET provider_id") -> 1
                s.startsWith("INSERT OR REPLACE INTO sms_provider_retry_v1") -> {
                    retryRows[args[0] as String] = mapOf(
                        "wire_identity" to args[0], "subscription_id" to args[1], "sender" to args[2],
                        "reference" to args[3], "body" to args[4], "received_at" to args[5],
                        "generation" to args[6],
                    )
                    1
                }
                s.startsWith("DELETE FROM sms_provider_retry_v1") -> {
                    retryRows.remove(args[0] as String); 1
                }
                else -> 0
            }
        }

        override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> {
            val s = sql.trim()
            return when {
                s.startsWith("SELECT generation, received_at, attempted, provider_id") ->
                    listOf(mapOf("generation" to 1L, "received_at" to 1L, "attempted" to 0, "provider_id" to null, "alert_decided" to 0))
                s.startsWith("SELECT alert_decided") -> listOf(mapOf("alert_decided" to 0))
                s.startsWith("SELECT wire_identity, subscription_id") -> retryRows.values.toList()
                else -> emptyList()
            }
        }

        override fun <T> transaction(block: () -> T): T = block()
    }

    private class FakeStore(private val throwSave: Boolean = false) : SmsStore {
        val saved = mutableListOf<StoredMessage>()
        override fun insert(message: StoredMessage): InsertResult = InsertResult.INSERTED
        override fun markRead(id: Long): Boolean = false
        override fun onAlert(id: Long, shownAt: Long) = Unit
        override fun unread(subscriptionId: Int?): List<StoredRow> = emptyList()
        override fun count(): Int = 0
        override fun recordCompleted(marker: CompletedMarker) = Unit
        override fun completedMarkers(since: Long): List<CompletedMarker> = emptyList()
        override fun findByProviderId(providerId: Long): StoredRow? = null
        override fun pruneCompleted(before: Long): Int = 0
        override fun saveAssembled(message: StoredMessage, marker: CompletedMarker): InsertResult {
            saved += message
            if (throwSave) throw RuntimeException("store rollback")
            return InsertResult.INSERTED
        }
        override fun decideAlert(message: StoredMessage, shownAt: Long): Boolean = false
        override fun cancelAlert(message: StoredMessage): Boolean = false
        override fun saveBlockedSms(message: StoredMessage): InsertResult = InsertResult.DUPLICATE
        override fun blockedMessages(subscriptionId: Int): List<StoredRow> = emptyList()
        override fun keywordRules(): List<org.evensteven.smspersistence.SmsKeywordRule> = emptyList()
        override fun auditSmsDecision(entry: org.evensteven.smspersistence.SmsAuditEntry) = Unit
        override fun close() = Unit
    }

    private fun delivery(db: SqlDatabase, gateway: SmsProviderGateway, store: SmsStore,
                         storageReasons: MutableList<String>): DurableSmsDelivery =
        DurableSmsDelivery(
            store, SqliteDeliveryJournal(db), gateway, SmsRoleGate { true },
            log = {}, alertMode = InboundAlertMode.ALL,
            postStorageFailureAlert = { storageReasons += it; AlertOutcome.Posted },
        ) { AlertOutcome.Posted }

    @Test
    fun journalReserveThrowStillTriesProvider() {
        val root = File("/var/tmp/opencode/1513-reserve-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val reasons = mutableListOf<String>()
            val db = FakeRetryDb().apply { failReserve = true }
            val gateway = FakeGateway(ProviderInsert.Inserted(7L))
            val d = delivery(db, gateway, FakeStore(), reasons)
            val r = d.deliver(complete)
            assertEquals(DeliveryStatus.HELD_UNCERTAIN, r.status)
            // #1513 item 2: the provider write was tried even though the journal threw.
            assertEquals(1, gateway.insertCalls)
            // The provider took the text: no loss notice.
            assertEquals(emptyList<String>(), reasons)
        } finally { release(); root.deleteRecursively() }
    }

    @Test
    fun journalReserveThrowProviderFailedStillAlerts() {
        val root = File("/var/tmp/opencode/1513-reservefail-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val reasons = mutableListOf<String>()
            val db = FakeRetryDb().apply { failReserve = true }
            val gateway = FakeGateway(ProviderInsert.Failed("provider down"))
            val d = delivery(db, gateway, FakeStore(), reasons)
            d.deliver(complete)
            assertEquals(1, gateway.insertCalls)
            assertEquals(listOf(STORE_SAVE_FAILED), reasons)
        } finally { release(); root.deleteRecursively() }
    }

    @Test
    fun saveAssembledThrowStillTriesProvider() {
        val root = File("/var/tmp/opencode/1513-save-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val reasons = mutableListOf<String>()
            val db = FakeRetryDb()
            val gateway = FakeGateway(ProviderInsert.Inserted(7L))
            val d = delivery(db, gateway, FakeStore(throwSave = true), reasons)
            d.deliver(complete)
            assertEquals(1, gateway.insertCalls)
            // The provider fallback took the text, so no loss notice (review: success
            // supersedes the prior fail-closed expectation).
            assertEquals(emptyList<String>(), reasons)
        } finally { release(); root.deleteRecursively() }
    }

    @Test
    fun saveAssembledThrowProviderFailedDoubleFailureStillAlerts() {
        val root = File("/var/tmp/opencode/1513-savedouble-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val reasons = mutableListOf<String>()
            val db = FakeRetryDb()
            val gateway = FakeGateway(ProviderInsert.Failed("provider down"))
            val d = delivery(db, gateway, FakeStore(throwSave = true), reasons)
            d.deliver(complete)
            assertEquals(1, gateway.insertCalls)
            assertEquals(listOf(STORE_SAVE_FAILED), reasons)
        } finally { release(); root.deleteRecursively() }
    }

    @Test
    fun beginAttemptThrowStillTriesProvider() {
        val root = File("/var/tmp/opencode/1513-begin-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val reasons = mutableListOf<String>()
            val db = FakeRetryDb().apply { throwBegin = true }
            val gateway = FakeGateway(ProviderInsert.Inserted(7L))
            val d = delivery(db, gateway, FakeStore(), reasons)
            d.deliver(complete)
            assertEquals(1, gateway.insertCalls)
        } finally { release(); root.deleteRecursively() }
    }

    @Test
    fun failedInsertRecordsStartupRetry() {
        val root = File("/var/tmp/opencode/1513-retryrec-${System.nanoTime()}").apply { mkdirs() }
        capture(root)
        try {
            val db = FakeRetryDb()
            val journal = SqliteDeliveryJournal(db)
            val gateway = FakeGateway(ProviderInsert.Failed("no room"))
            val d = delivery(db, gateway, FakeStore(), mutableListOf())
            d.deliver(complete)
            val pending = journal.pendingRetries()
            assertEquals(1, pending.size)
            assertEquals(identity, pending[0].wireIdentity)
            assertEquals("hello1513", pending[0].message.body)
        } finally { release(); root.deleteRecursively() }
    }

    private fun recorded(block: () -> Unit) {
        val root = java.nio.file.Files.createTempDirectory("sms1513").toFile()
        capture(root)
        try { block() } finally { release(); root.deleteRecursively() }
    }

    /** A provider that runs [onInsert] while the insert is under way. */
    private class HookGateway(private val onInsert: (StoredMessage) -> ProviderInsert) : SmsProviderGateway {
        val inserted = mutableListOf<StoredMessage>()
        var existing: Long? = null
        override fun insert(message: StoredMessage): ProviderInsert { inserted += message; return onInsert(message) }
        override fun findProviderId(message: StoredMessage): Long? = existing
        override fun markRead(providerId: Long): Boolean = false
    }

    @Test
    fun textIsNotedBeforeTheInsertSoAKillInTheMiddleLosesNothing() = recorded {
        val db = FakeRetryDb()
        var notedDuringInsert = 0
        delivery(db, HookGateway { notedDuringInsert = db.retryRows.size; ProviderInsert.Inserted(7L) }, FakeStore(), mutableListOf()).deliver(complete)
        assertEquals("noted while the insert runs", 1, notedDuringInsert)
        assertEquals("forgotten once stored", 0, db.retryRows.size)
    }

    @Test
    fun everyFailureBeforeTheInsertLeavesTheTextNoted() = recorded {
        // The role goes at each gate in turn, from the first one after the entry gate on.
        for (allowed in 2..5) {
            val db = FakeRetryDb(); var asked = 0; val gateway = HookGateway { ProviderInsert.Inserted(7L) }
            DurableSmsDelivery(FakeStore(), SqliteDeliveryJournal(db), gateway, SmsRoleGate { ++asked < allowed },
                log = {}, alertMode = InboundAlertMode.ALL, postStorageFailureAlert = { AlertOutcome.Posted }) { AlertOutcome.Posted }.deliver(complete)
            assertEquals("role lost at check $allowed: stored or noted, never neither", 1, gateway.inserted.size + db.retryRows.size)
        }
    }

    @Test
    fun roleLostDuringTheInsertKeepsTheTextForLater() = recorded {
        val db = FakeRetryDb()
        delivery(db, HookGateway { throw SecurityException("role") }, FakeStore(), mutableListOf()).deliver(complete)
        assertEquals(1, db.retryRows.size)
    }

    @Test
    fun retryStoresTheTextOnceAndKeepsAFailure() = recorded {
        val db = FakeRetryDb()
        val journal = SqliteDeliveryJournal(db)
        delivery(db, HookGateway { ProviderInsert.Failed("full") }, FakeStore(), mutableListOf()).deliver(complete)
        assertEquals(0, journal.retryProviderInserts(HookGateway { ProviderInsert.Failed("full") }))
        assertEquals(1, db.retryRows.size)
        val good = HookGateway { ProviderInsert.Inserted(9L) }
        assertEquals(1, journal.retryProviderInserts(good))
        assertEquals("hello1513", good.inserted.single().body)
        assertEquals(0, journal.retryProviderInserts(good))
        assertEquals(1, good.inserted.size)
    }

    @Test
    fun retryAfterAKillBehindTheInsertAddsNoCopy() = recorded {
        val db = FakeRetryDb()
        delivery(db, HookGateway { ProviderInsert.Failed("killed") }, FakeStore(), mutableListOf()).deliver(complete)
        val there = HookGateway { error("must not insert again") }.apply { existing = 12L }
        assertEquals(1, SqliteDeliveryJournal(db).retryProviderInserts(there))
        assertEquals(0, there.inserted.size)
        assertEquals(0, db.retryRows.size)
    }

    @Test
    fun rowThatReadsBackDifferentlyIsNotInsertedAgain() = recorded {
        val db = FakeRetryDb()
        delivery(db, HookGateway { ProviderInsert.Failed(org.evensteven.phone.sms.UNVERIFIED_INBOX_ROW) }, FakeStore(), mutableListOf()).deliver(complete)
        assertEquals(0, db.retryRows.size)
    }

    @Test
    fun textSavedWithoutOurDatabaseStillRingsTheOrdinaryNotice() = recorded {
        for (broken in listOf("reserve", "save", "begin")) {
            var notices = 0
            val db = FakeRetryDb().apply { failReserve = broken == "reserve"; throwBegin = broken == "begin" }
            DurableSmsDelivery(
                FakeStore(throwSave = broken == "save"), SqliteDeliveryJournal(db), FakeGateway(ProviderInsert.Inserted(7L)),
                SmsRoleGate { true }, log = {}, alertMode = InboundAlertMode.ALL,
                postStorageFailureAlert = { error("no failure notice: the text is stored") },
            ) { notices++; AlertOutcome.Posted }.deliver(complete)
            assertEquals(broken, 1, notices)
        }
    }

    @Test
    fun onlyOtherPduTypesAreNoAnnouncement() {
        fun pdu(type: Int) = byteArrayOf(0x8C.toByte(), type.toByte(), 0)
        assertEquals(listOf(0x80, 0x81, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88), (0x80..0x90).filter { MmsWire.isOtherPdu(pdu(it)) })
        assertEquals(false, MmsWire.isOtherPdu(ByteArray(0)))
    }
}
