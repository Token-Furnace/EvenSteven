package org.evensteven.phone.sms

import java.sql.Connection
import java.sql.DriverManager
import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.sms.eligibility.AlertOutcome
import org.evensteven.phone.sms.eligibility.DeliveryStatus
import org.evensteven.phone.sms.eligibility.DurableSmsDelivery
import org.evensteven.phone.sms.eligibility.IntakeOutcome
import org.evensteven.phone.sms.eligibility.SqliteDeliveryJournal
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #1014, on real SQLite with the real delivery path: a deleted text leaves no copy in inbound_sms. */
class PrivateInboundCopiesTest {

    private val connection: Connection = DriverManager.getConnection("jdbc:sqlite::memory:")
    private val sql = JdbcSqlDatabase(connection)
    private val store = SqliteSmsStore(sql)
    private val journal = SqliteDeliveryJournal(sql)
    private val copies = PrivateInboundCopies(sql)
    private val gateway = object : SmsProviderGateway {
        var nextId = 41L
        var acknowledges = true
        override fun insert(message: StoredMessage): ProviderInsert {
            val id = nextId++
            return if (acknowledges) ProviderInsert.Inserted(id) else ProviderInsert.Failed("lost")
        }
        override fun findProviderId(message: StoredMessage): Long? = null
        override fun markRead(providerId: Long): Boolean = false
    }

    @After
    fun close() = connection.close()

    private fun receive(identity: String, sender: String, body: String, at: Long, sub: Int = 1): DeliveryStatus =
        DurableSmsDelivery(store, journal, gateway, SmsRoleGate { true }) { AlertOutcome.Posted }.deliver(
            IntakeOutcome.Complete(
                message = AssembledMessage(key = MessageKey(sub, sender, 7), body = body, partCount = 1, completedAt = at),
                contact = ContactResult.Found,
                wireIdentity = identity,
                alertAllowed = true,
            ),
        ).status

    private fun bodies(): List<String> =
        sql.query("SELECT body FROM inbound_sms ORDER BY id").map { it.getValue("body") as String }

    @Test
    fun oneReceivedTextLosesExactlyItsOwnCopy() {
        assertEquals(DeliveryStatus.STORED, receive("w1", "+15550100", "same", 100))
        assertEquals(DeliveryStatus.STORED, receive("w2", "+15550100", "same", 200))
        assertEquals(DeliveryStatus.STORED, receive("w3", "+15550101", "other", 300))
        // The premise of the defect: delivery leaves the copy without a provider id.
        assertEquals(3, sql.query("SELECT id FROM inbound_sms WHERE provider_id IS NULL").size)
        sql.execute("INSERT INTO sms_alert (message_id, shown_at) SELECT id, 1 FROM inbound_sms WHERE received_at < ?", listOf(1000L))

        assertTrue(copies.remove(null, setOf(41L), emptyMap()))

        assertEquals(listOf("same", "other"), bodies())
        assertEquals(1, sql.query("SELECT id FROM inbound_sms WHERE received_at = 200").size)
        assertEquals(2, sql.query("SELECT message_id FROM sms_alert").size)
    }

    @Test
    fun aCopyWhoseAcknowledgmentWasLostIsFoundByItsContent() {
        gateway.acknowledges = false
        assertEquals(DeliveryStatus.HELD_UNCERTAIN, receive("w1", "+15550100", "first", 100))
        assertEquals(DeliveryStatus.HELD_UNCERTAIN, receive("w2", "+15550100", "second", 200))

        assertTrue(copies.remove(null, setOf(41L), mapOf(41L to InboxText(1, "+15550100", "first", 100))))

        assertEquals(listOf("second"), bodies())
        // Android delivers the same message again: it must not come back.
        assertEquals(DeliveryStatus.DUPLICATE, receive("w1", "+15550100", "first", 100))
        assertEquals(listOf("second"), bodies())
    }

    @Test
    fun aThreadLosesAllItsCopiesOnItsOwnSimOnly() {
        receive("w1", "+15550100", "a", 100)
        receive("w2", "+15550100", "b", 200)
        receive("w3", "+15550100", "other sim", 300, sub = 2)
        receive("w4", "+15550101", "other sender", 400)

        assertTrue(copies.remove(CarrierSmsHistoryMapper.carrierThreadKey(1, "+15550100"), emptySet(), emptyMap()))

        assertEquals(listOf("other sim", "other sender"), bodies())
    }

    @Test
    fun onlyTheSelectedInternationalThreadLosesItsNationalCopy() {
        receive("w1", "02040012345", "a", 100, sub = 1)
        receive("w2", "02040012345", "other sim", 200, sub = 2)
        receive("w3", "+442040012345", "other country", 300, sub = 1)
        val thread = CarrierSmsHistoryMapper.carrierThreadKey(1, "+642040012345", "NZ")
        assertTrue(copies.remove(thread, emptySet(), emptyMap(), mapOf(1 to "NZ", 2 to "GB")))
        assertEquals(listOf("other sim", "other country"), bodies())
    }

    @Test
    fun aCopyThatSurvivesTheDeleteIsReported() {
        receive("w1", "+15550100", "a", 100)
        sql.execute("CREATE TRIGGER keep BEFORE DELETE ON inbound_sms BEGIN SELECT RAISE(IGNORE); END")
        assertFalse(copies.remove(null, setOf(41L), emptyMap()))
    }
}
