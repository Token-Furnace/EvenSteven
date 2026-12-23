package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoipMessageRecordMapperTest {

    @Test
    fun roundTrip_preservesEachStatusDirectionAndTransport() {
        val base = VoipMessage(
            id = "msg-1",
            threadKey = "acc-1|alice@pbx.local",
            accountId = "acc-1",
            remoteAddress = "alice@pbx.local",
            remoteDisplayName = "Alice",
            body = "hello",
            direction = VoipMessageDirection.OUTGOING,
            status = VoipMessageStatus.QUEUED,
            transport = VoipMessageTransport.SIP_SIMPLE,
            timestampMs = 1_700_000_000_123L,
            isRead = true,
            errorDetail = ""
        )

        val statuses = listOf(
            VoipMessageStatus.QUEUED,
            VoipMessageStatus.SENDING,
            VoipMessageStatus.SENT,
            VoipMessageStatus.DELIVERED,
            VoipMessageStatus.FAILED,
            VoipMessageStatus.REJECTED,
            VoipMessageStatus.RECEIVED,
            VoipMessageStatus.UNKNOWN
        )
        val directions = listOf(VoipMessageDirection.INCOMING, VoipMessageDirection.OUTGOING)
        val transports = listOf(VoipMessageTransport.SIP_SIMPLE, VoipMessageTransport.VOIP_SMS_GATEWAY)

        for (status in statuses) {
            for (direction in directions) {
                for (transport in transports) {
                    val msg = base.copy(
                        id = "id-${status.name}-${direction.name}-${transport.name}",
                        direction = direction,
                        status = status,
                        transport = transport,
                        isRead = direction == VoipMessageDirection.OUTGOING,
                        errorDetail = if (status == VoipMessageStatus.FAILED) "sip 486 Busy Here" else ""
                    )
                    val record = VoipMessageRecordMapper.toRecord(msg)
                    val restored = VoipMessageRecordMapper.fromRecord(record)
                    assertEquals("round-trip mismatch for $status/$direction/$transport", msg, restored)
                }
            }
        }
    }

    @Test
    fun toRecord_usesPersistedKeysAndValueFormats() {
        val msg = VoipMessage(
            id = "m1",
            threadKey = "acc|peer",
            accountId = "acc",
            remoteAddress = "peer",
            remoteDisplayName = "Peer",
            body = "body",
            direction = VoipMessageDirection.INCOMING,
            status = VoipMessageStatus.RECEIVED,
            transport = VoipMessageTransport.SIP_SIMPLE,
            timestampMs = 42L,
            isRead = false,
            errorDetail = ""
        )

        val record = VoipMessageRecordMapper.toRecord(msg)

        assertEquals(
            linkedSetOf(
                "id", "thread_key", "account_id", "remote_address", "remote_display_name",
                "body", "direction", "status", "transport", "timestamp_ms", "is_read", "error_detail"
            ),
            record.keys
        )
        assertEquals("m1", record["id"])
        assertEquals("acc|peer", record["thread_key"])
        assertEquals("acc", record["account_id"])
        assertEquals("peer", record["remote_address"])
        assertEquals("Peer", record["remote_display_name"])
        assertEquals("body", record["body"])
        assertEquals("INCOMING", record["direction"])
        assertEquals("RECEIVED", record["status"])
        assertEquals("SIP_SIMPLE", record["transport"])
        assertEquals(42L, record["timestamp_ms"])
        assertEquals(0, record["is_read"])
        assertEquals("", record["error_detail"])
    }

    private fun validRecord(): MutableMap<String, Any?> = mutableMapOf(
        "id" to "m2",
        "thread_key" to "acc|peer",
        "account_id" to "acc",
        "remote_address" to "peer",
        "remote_display_name" to "Peer",
        "body" to "hi",
        "direction" to "OUTGOING",
        "status" to "SENT",
        "transport" to "SIP_SIMPLE",
        "timestamp_ms" to 99L,
        "is_read" to 1,
        "error_detail" to "detail"
    )

    @Test
    fun fromRecord_unknownStatusMapsToUnknownNeverReceived() {
        val record = validRecord().apply { put("status", "BOGUS") }

        val msg = VoipMessageRecordMapper.fromRecord(record)

        requireNotNull(msg)
        assertEquals(VoipMessageStatus.UNKNOWN, msg.status)
        // A bad status does not affect an otherwise valid row.
        assertEquals(VoipMessageTransport.SIP_SIMPLE, msg.transport)
        assertEquals(VoipMessageDirection.OUTGOING, msg.direction)
        assertEquals("detail", msg.errorDetail)
    }

    @Test
    fun fromRecord_missingStatusMapsToUnknown() {
        val record = validRecord().apply { remove("status") }

        val msg = VoipMessageRecordMapper.fromRecord(record)

        requireNotNull(msg)
        assertEquals(VoipMessageStatus.UNKNOWN, msg.status)
    }

    @Test
    fun fromRecord_unknownTransportDropsRowFailClosed() {
        val record = validRecord().apply { put("transport", "CARRIER_PIGEON") }

        assertNull(VoipMessageRecordMapper.fromRecord(record))
    }

    @Test
    fun fromRecord_missingTransportDropsRowFailClosed() {
        val record = validRecord().apply { remove("transport") }

        assertNull(VoipMessageRecordMapper.fromRecord(record))
    }

    @Test
    fun fromRecord_unknownDirectionStillFallsBackToIncoming() {
        val record = validRecord().apply { put("direction", "SIDEWAYS") }

        val msg = VoipMessageRecordMapper.fromRecord(record)

        requireNotNull(msg)
        assertEquals(VoipMessageDirection.INCOMING, msg.direction)
    }

    @Test
    fun fromRecord_missingOptionalFieldsUseDefaults() {
        val record = mapOf<String, Any?>(
            "id" to "m3",
            "thread_key" to "acc|peer",
            "account_id" to "acc",
            "remote_address" to "peer",
            "remote_display_name" to "Peer",
            "body" to "hi",
            "direction" to "OUTGOING",
            "status" to "SENT",
            "transport" to "SIP_SIMPLE",
            "timestamp_ms" to 100L
            // is_read missing, error_detail missing
        )

        val msg = VoipMessageRecordMapper.fromRecord(record)

        requireNotNull(msg)
        assertFalse("missing is_read should default to false (0 != 0)", msg.isRead)
        assertEquals("", msg.errorDetail)
        assertEquals(VoipMessageDirection.OUTGOING, msg.direction)
        assertEquals(VoipMessageStatus.SENT, msg.status)
    }

    @Test
    fun fromRecord_errorDetailFreeTextPreservedVerbatim() {
        val weird = "  SIP/2.0 488 Not Acceptable Here\n\t<weird>\"chars\" & 'more'  "
        val record = mapOf<String, Any?>(
            "id" to "m4",
            "thread_key" to "acc|peer",
            "account_id" to "acc",
            "remote_address" to "peer",
            "remote_display_name" to "Peer",
            "body" to "hi",
            "direction" to "OUTGOING",
            "status" to "FAILED",
            "transport" to "SIP_SIMPLE",
            "timestamp_ms" to 100L,
            "is_read" to 1,
            "error_detail" to weird
        )

        val msg = VoipMessageRecordMapper.fromRecord(record)

        requireNotNull(msg)
        assertEquals(weird, msg.errorDetail)
    }

    @Test
    fun fromRecord_missingRequiredFieldReturnsNull() {
        val base = mutableMapOf<String, Any?>(
            "id" to "m5",
            "thread_key" to "acc|peer",
            "account_id" to "acc",
            "remote_address" to "peer",
            "remote_display_name" to "Peer",
            "body" to "hi",
            "direction" to "INCOMING",
            "status" to "RECEIVED",
            "transport" to "SIP_SIMPLE",
            "timestamp_ms" to 100L,
            "is_read" to 0,
            "error_detail" to ""
        )

        val required = listOf(
            "id", "thread_key", "account_id", "remote_address",
            "remote_display_name", "body", "timestamp_ms"
        )
        for (key in required) {
            val copy = base.toMutableMap()
            copy.remove(key)
            assertNull("missing required field '$key' should return null", VoipMessageRecordMapper.fromRecord(copy))
        }
    }

    @Test
    fun fromRecord_acceptsNumericIsReadAsStoredBySqlite() {
        val base = mutableMapOf<String, Any?>(
            "id" to "m6",
            "thread_key" to "acc|peer",
            "account_id" to "acc",
            "remote_address" to "peer",
            "remote_display_name" to "Peer",
            "body" to "hi",
            "direction" to "INCOMING",
            "status" to "RECEIVED",
            "transport" to "SIP_SIMPLE",
            "timestamp_ms" to 100L,
            "error_detail" to ""
        )

        base["is_read"] = 1
        assertTrue(VoipMessageRecordMapper.fromRecord(base)!!.isRead)
        base["is_read"] = 0
        assertFalse(VoipMessageRecordMapper.fromRecord(base)!!.isRead)
    }
}
