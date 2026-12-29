package org.evensteven.phone.sms.eligibility

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import org.evensteven.phone.ui.HeldTextLive
import org.evensteven.phone.ui.HeldTextRow
import org.evensteven.smsinbound.AssembledMessage
import org.evensteven.smsinbound.MessageKey
import org.evensteven.smspersistence.JdbcSqlDatabase
import org.evensteven.smspersistence.SqliteSmsStore
import org.evensteven.smspersistence.StoredMessage
import org.evensteven.smsprovider.ContactResult
import org.evensteven.smsprovider.ProviderInsert
import org.evensteven.smsprovider.SmsProviderGateway
import org.evensteven.smsprovider.SmsRoleGate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A text Android refuses while notifications work: real delivery, journal and held queue on real SQLite. */
class HeldTextAlertTest {
    private val connection: Connection = DriverManager.getConnection("jdbc:sqlite::memory:")
    private val sql = JdbcSqlDatabase(connection).also { HeldTextQueue.schema(it) }
    private val journal = SqliteDeliveryJournal(sql)
    private var refuses = true
    private val gateway = object : SmsProviderGateway {
        override fun insert(message: StoredMessage): ProviderInsert =
            if (refuses) ProviderInsert.Failed("SQLiteFullException: full") else ProviderInsert.Inserted(5)
        override fun findProviderId(message: StoredMessage): Long? = null
        override fun markRead(providerId: Long): Boolean = false
    }
    private val notices = mutableListOf<Long>()
    private var roleHeld = true
    private var consented = true

    @After
    fun close() = connection.close()

    private fun complete(identity: String, body: String) = IntakeOutcome.Complete(
        message = AssembledMessage(key = MessageKey(1, "+15550100", 7), body = body, partCount = 1, completedAt = 100),
        contact = ContactResult.Found,
        wireIdentity = identity,
        alertAllowed = true,
    )

    private fun raise(complete: IntakeOutcome.Complete, reason: String, databaseDown: Boolean = false) =
        HeldTextAlert.raise(
            reason,
            roleHeld = { roleHeld },
            consented = { consented },
            enqueue = {
                check(!databaseDown)
                with(complete.message) {
                    HeldTextQueue.enqueue(
                        sql, HeldTextQueue.keyOf(complete), key.subscriptionId, key.sender,
                        key.reference, body, completedAt, reason,
                    )
                }
            },
            show = { notices.add(it) },
        )

    private fun receive(identity: String, body: String) = complete(identity, body).let { text ->
        DurableSmsDelivery(
            SqliteSmsStore(sql), journal, gateway, SmsRoleGate { true },
            postStorageFailureAlert = { raise(text, it) },
        ) { AlertOutcome.Posted }.deliver(text)
    }

    private fun rows() = HeldTextQueue.rows(sql)

    @Test
    fun refusedWhileNotificationsWorkQueuesTheTextAndShowsItsRow() {
        receive("w1", "hello")
        assertEquals(listOf("hello"), rows().map { it.body })
        assertEquals(listOf(rows().single().id), notices)
    }

    @Test
    fun aDuplicateDeliveryMakesNoSecondRow() {
        receive("w1", "hello")
        receive("w1", "hello")
        assertEquals(1, rows().size)
        // Also when it is raised again at the next start: same row, so the same notice.
        raise(complete("w1", "hello"), "held_at_start")
        assertEquals(1, rows().size)
        assertEquals(1, notices.distinct().size)
    }

    @Test
    fun twoTextsStayApartAndDiscardRemovesOnlyItsOwn() {
        receive("w1", "same")
        receive("w2", "same")
        assertEquals(2, notices.distinct().size)

        discardHeldText(sql, notices[0])

        assertEquals(listOf(notices[1]), rows().map { it.id })
        // Neither the next start nor a retry brings the discarded one back.
        assertEquals(listOf("w2"), journal.pendingRetries().map { it.wireIdentity })
        assertTrue(journal.unacknowledgedHeld().none { it.wireIdentity == "w1" })
    }

    @Test
    fun aRetryThatStoresTheTextClearsItsRowAndNotice() {
        receive("w1", "hello")
        val cleared = mutableListOf<Long>()
        fun retry() = journal.retryProviderInserts(gateway) { key -> clearStoredHeldText(sql, key, cleared::add) }

        retry()
        assertEquals(1, rows().size)
        refuses = false
        retry()

        assertEquals(notices.distinct(), cleared)
        assertTrue(rows().isEmpty())
    }

    @Test
    fun withoutThePrivateDatabaseTheTextStillGetsItsOwnNotice() {
        assertEquals(AlertOutcome.Posted, raise(complete("w1", "a"), STORE_SAVE_FAILED, databaseDown = true))
        assertEquals(AlertOutcome.Posted, raise(complete("w2", "b"), STORE_SAVE_FAILED, databaseDown = true))
        assertTrue(notices.all { it < -1L })
        assertNotEquals(notices[0], notices[1])
    }

    @Test
    fun lostRoleSuppressesOnlyKeptCopies() {
        roleHeld = false
        assertEquals(AlertOutcome.Suppressed("role_lost"), raise(complete("w1", "a"), "x"))
        assertTrue(rows().isEmpty())
        assertEquals(AlertOutcome.Posted, raise(complete("w2", "b"), STORE_SAVE_FAILED))
        assertEquals(1, notices.size)
    }

    @Test
    fun beforeConsentTheTextIsQueuedAndNotShown() {
        consented = false
        receive("w1", "hello")
        assertEquals(1, rows().size)
        assertTrue(notices.isEmpty())
    }

    @Test
    fun openAppPopupsComeOneAfterAnotherWithoutASecondCopy() {
        fun row(id: Long) = HeldTextRow("s", "b$id", "", "", id)
        val first = -900_001L
        val second = -900_002L
        HeldTextLive.add(row(first))
        HeldTextLive.add(row(second))
        HeldTextLive.add(row(first))
        fun shown(tapped: HeldTextRow? = null) = HeldTextLive.state.value.popup(tapped)?.id

        assertEquals(first, shown())
        assertEquals(second, shown(row(second)))
        HeldTextLive.remove(second)
        assertEquals(first, shown(row(second)))
        HeldTextLive.remove(first)
        assertNull(shown())
    }

    @Test
    fun theLiveAlertGoesThroughTheQueueAndTheApprovedNotice() {
        val live = File("src/main/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt").readText()
            .substringAfter("internal fun postCarrierStorageFailureAlert(").substringBefore("private fun queueHeldText(")
        assertTrue(live.contains("HeldTextAlert.raise("))
        assertTrue(live.contains("enqueue = { queueHeldText(context, complete, reason) }"))
        assertTrue(live.contains("HeldTextPopup.show("))
        assertTrue(!live.contains("Notification.Builder"))
    }
}
