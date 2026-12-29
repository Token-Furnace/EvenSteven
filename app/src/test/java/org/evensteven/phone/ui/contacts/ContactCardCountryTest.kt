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
    @Test fun oneLocalContactCannotAcquireTwoInternationalIdentities() {
        fun sim(country: String) = SimLineDescriptor(
            CallLineId.Sim("test", "phone", country, 0), 0, country, homeCountry = country,
        )
        val nz = sim("NZ")
        val gb = sim("GB")
        val contact = DeviceContact(id = "test", name = "A", number = "020 4001 2345")
        fun incoming(sim: SimLineDescriptor, address: String) = UnifiedCallRecord(
            uniqueKey = sim.systemLabel, transportType = CallTransportType.CELLULAR,
            lineId = sim.id, lineLabel = sim.systemLabel, remoteNumber = address, remoteName = "",
            direction = CallDirection.INCOMING, timestampMs = 1L, durationSec = 0L,
        )
        val kiwi = incoming(nz, "+642040012345")
        val british = incoming(gb, "+442040012345")
        val rows = listOf(kiwi, british)
        fun matches(person: DeviceContact, vararg sims: SimLineDescriptor) =
            contactCardState(person, AvailableLinesSnapshot(sims.toList(), emptyList()), rows)
                .history.map { it.record.uniqueKey }

        assertEquals(listOf("NZ"), matches(contact, nz))
        assertEquals(listOf("GB"), matches(contact, gb))
        assertEquals(listOf("GB"), matches(contact.copy(number = british.remoteNumber), nz, gb))
        assertEquals(emptyList<String>(), matches(contact, nz, gb))
        assertEquals(emptyList<String>(), matches(contact, gb, nz))
        assertEquals(listOf("NZ"), matches(contact.copy(sourceCall = kiwi), gb, nz))
        val localRows = listOf(incoming(gb, contact.number), incoming(nz, contact.number))
        val local = contactCardState(contact.copy(sourceCall = localRows.last()),
            AvailableLinesSnapshot(listOf(gb, nz), emptyList()), localRows)
        assertEquals(listOf("NZ"), local.history.map { it.record.uniqueKey })
        val shortCode = contactCardState(contact.copy(number = "1"),
            AvailableLinesSnapshot(listOf(gb), emptyList()), listOf(incoming(gb, "-1"), incoming(gb, "1")))
        assertEquals(listOf("1"), shortCode.history.map { it.record.remoteNumber })
    }

    @Test fun eachHistoryRowUsesItsOwnSimAndNeverBorrowsOneForSip() {
        fun line(id: String, iso: String) = SimLineDescriptor(
            CallLineId.Sim("test", "phone", id, 0), 0, id, homeCountry = iso,
        )
        val nz = line("a", "NZ")
        val other = line("b", "ES") // No conflicting reading of the NZ local form.
        val lines = AvailableLinesSnapshot(listOf(other, nz), emptyList())
        val contact = DeviceContact(id = "test", name = "A", number = "020 4001 2345")
        fun row(id: String, line: CallLineId?, transport: CallTransportType = CallTransportType.CELLULAR) =
            UnifiedCallRecord(
                uniqueKey = id, transportType = transport, lineId = line, lineLabel = id,
                remoteNumber = "+642040012345", remoteName = "", direction = CallDirection.INCOMING,
                timestampMs = 1L, durationSec = 0L,
            )
        val calls = listOf(row("wrong", other.id), row("unknown", null),
            row("sip", CallLineId.Sip("c"), CallTransportType.SIP), row("right", nz.id))
        val card = contactCardState(contact, lines, calls)
        assertEquals(listOf("right"), card.history.map { it.record.uniqueKey })
        assertEquals(contact.number, card.displayNumber)
    }
}
