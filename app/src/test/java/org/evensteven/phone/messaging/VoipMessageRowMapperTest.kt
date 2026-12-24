package org.evensteven.phone.messaging

import org.evensteven.phone.eventlog.messages.VoipMessageRow
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM pins for the domain <-> encrypted-row bridge: a round trip must keep every
 * field, and the fail-closed mapping policy of [VoipMessageRecordMapper] must
 * apply unchanged on the storage boundary (unknown transport drops the row,
 * unknown status becomes UNKNOWN, is_read accepts INTEGER 0/1).
 */
class VoipMessageRowMapperTest {

    private fun message(
        id: String = "msg-1",
        status: VoipMessageStatus = VoipMessageStatus.SENT,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
        isRead: Boolean = true,
    ) = VoipMessage(
        id = id,
        threadKey = "acc-1|100@pbx.example",
        accountId = "acc-1",
        remoteAddress = "100@pbx.example",
        remoteDisplayName = "Peer 100",
        body = "made-up fixture body",
        direction = VoipMessageDirection.OUTGOING,
        status = status,
        transport = transport,
        timestampMs = 1_700_000_000_123,
        isRead = isRead,
        errorDetail = "SIP 408 Request Timeout",
    )

    @Test
    fun roundTripKeepsEveryField() {
        val original = message()
        val back = VoipMessageRowMapper.fromRow(VoipMessageRowMapper.toRow(original))
        assertEquals(original, back)
    }

    @Test
    fun incomingUnreadRoundTripKeepsReadFlag() {
        val original = message(isRead = false).copy(direction = VoipMessageDirection.INCOMING, status = VoipMessageStatus.RECEIVED)
        val row = VoipMessageRowMapper.toRow(original)
        assertEquals(0, row.isRead)
        assertFalse(VoipMessageRowMapper.fromRow(row)!!.isRead)
    }

    @Test
    fun unknownTransportDropsTheRowInsteadOfGuessing() {
        val row = VoipMessageRowMapper.toRow(message()).copy(transport = "NOT_A_TRANSPORT")
        assertNull(VoipMessageRowMapper.fromRow(row))
    }

    @Test
    fun unknownStatusMapsToUnknownNeverReceived() {
        val row = VoipMessageRowMapper.toRow(message()).copy(status = "FUTURE_STATUS")
        assertEquals(VoipMessageStatus.UNKNOWN, VoipMessageRowMapper.fromRow(row)!!.status)
    }

    @Test
    fun isReadAcceptsTheLegacyIntegerShape() {
        val row: VoipMessageRow = VoipMessageRowMapper.toRow(message()).copy(isRead = 1)
        assertTrue(VoipMessageRowMapper.fromRow(row)!!.isRead)
        assertFalse(VoipMessageRowMapper.fromRow(row.copy(isRead = 0))!!.isRead)
    }
}
