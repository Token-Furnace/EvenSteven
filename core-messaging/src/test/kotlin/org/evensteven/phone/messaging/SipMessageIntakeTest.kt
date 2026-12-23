package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Test

/** The steps of the app's SIP text intake over rows kept by id, as its database keeps them. */
class SipMessageIntakeTest {
    private val rows = linkedMapOf<String, VoipMessage>()
    private val announced = mutableListOf<String>()

    private fun row(account: String, id: String, transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE) =
        VoipMessageFactory.incoming(account, "2265550199@pbx.example", "", "hello", transport, id, 1L, { "new" })

    private fun receive(account: String, messageId: String) {
        val id = SipMessageIntake.newRowId(account, messageId) { rows[it] } ?: return
        rows[id] = row(account, id)
        announced += id
    }

    @Test
    fun `a repeated text is stored and announced once`() {
        repeat(3) { receive("a", "call-1") }
        assertEquals(1, rows.size)
        assertEquals(1, announced.size)
    }

    @Test
    fun `texts without an id are all kept`() {
        receive("a", "")
        receive("a", "")
        receive("a", " ")
        assertEquals(3, rows.size)
        assertEquals(3, announced.size)
    }

    @Test
    fun `the same id on another account is that account's own text`() {
        receive("a", "call-1")
        receive("b", "call-1")
        assertEquals(listOf("a", "b"), rows.values.map { it.accountId })
        assertEquals(2, announced.size)
    }

    @Test
    fun `a text stored under the bare id by an earlier version is not repeated`() {
        rows["call-1"] = row("a", "call-1")
        receive("a", "call-1")
        assertEquals(setOf("call-1"), rows.keys)
        assertEquals(emptyList<String>(), announced)
    }

    @Test
    fun `a bare id row of something else does not hide a new text`() {
        rows["call-1"] = row("a", "call-1")
        rows["call-2"] = row("a", "call-2", VoipMessageTransport.VOIP_SMS_GATEWAY)
        rows["call-3"] = VoipMessageFactory.outgoing(
            accountId = "a", remoteAddress = "2265550199@pbx.example", remoteDisplayName = "", body = "hello",
            status = VoipMessageStatus.SENT, externalId = "call-3", timestampMs = 1L, newId = { "new" },
        )
        receive("b", "call-1")
        receive("a", "call-2")
        receive("a", "call-3")
        assertEquals(3, announced.size)
        assertEquals(6, rows.size)
    }
}
