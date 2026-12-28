package org.evensteven.phone.ui.contacts

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Test

class ContactCardCountryTest {
    @Test fun eachHistoryRowUsesItsOwnSimAndNeverBorrowsOneForSip() {
        fun line(id: String, iso: String) = SimLineDescriptor(
            CallLineId.Sim("test", "phone", id, 0), 0, id, homeCountry = iso,
        )
        val nz = line("a", "NZ")
        val gb = line("b", "GB")
        val lines = AvailableLinesSnapshot(listOf(gb, nz), emptyList())
        val contact = DeviceContact(id = "test", name = "A", number = "020 4001 2345")
        fun row(id: String, line: CallLineId?, transport: CallTransportType = CallTransportType.CELLULAR) =
            UnifiedCallRecord(
                uniqueKey = id, transportType = transport, lineId = line, lineLabel = id,
                remoteNumber = "+642040012345", remoteName = "", direction = CallDirection.INCOMING,
                timestampMs = 1L, durationSec = 0L,
            )
        val calls = listOf(row("wrong", gb.id), row("unknown", null),
            row("sip", CallLineId.Sip("c"), CallTransportType.SIP), row("right", nz.id))
        val card = contactCardState(contact, lines, calls)
        assertEquals(listOf("right"), card.history.map { it.record.uniqueKey })
        assertEquals(contact.number, card.displayNumber)
    }
}
