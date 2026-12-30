package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IdentityBoundaryTest {
    @Test fun unknownSubscriptionDoesNotTurnNamesOrPrivateMarkersIntoNumbers() {
        fun key(raw: String) = CarrierSmsHistoryMapper.carrierThreadKey(3, raw)
        for ((name, phone) in listOf("Auth2025550100" to "2025550100", "-1" to "1", "sip:12345" to "12345")) {
            assertNotEquals(name, key(name), key(phone))
            val lookup = buildContactNameLookup(sequenceOf(name to "Other"))
            assertEquals(name, null, lookup[phone])
        }
        assertEquals(key("202 555 0100"), key("+12025550100"))
    }

    @Test fun anUnscopedContactCannotNameTwoDifferentInternationalCallers() {
        val ambiguous = "020 4001 2345" to "Unscoped"
        val british = "+442040012345" to "GB Contact"
        val kiwi = "+642040012345" to "NZ Contact"
        val regions = setOf("NZ", "GB", null)
        val alone = contactNamesByRegion(listOf(ambiguous), regions)
        assertEquals(true, alone.values.all { it.isEmpty() })
        val scoped = contactNamesByRegion(listOf(ambiguous, british, kiwi), regions)
        assertEquals("GB Contact", scoped.getValue("GB")["442040012345"])
        assertEquals("NZ Contact", scoped.getValue("NZ")["642040012345"])
        val single = contactNamesByRegion(listOf(ambiguous), setOf("NZ", null))
        assertEquals("Unscoped", single.getValue("NZ")["642040012345"])
    }

    @Test fun historyUsesTheOriginalSubscriptionEvenAfterDefaultSimChanges() {
        fun sim(sub: Int, iso: String) = BoundSimLine(
            SimLineDescriptor(CallLineId.Sim("test", "phone", "id$sub", 0), 0, "test", homeCountry = iso),
            "handle$sub", sub,
        )
        val sims = listOf(sim(1, "NZ"), sim(2, "GB"))
        fun row(id: Long, sub: Int, number: String) =
            CarrierSmsHistoryMapper.CarrierSmsRow(id, sub, number, "body", id, 1, false)
        val rows = listOf(
            row(1, 1, "020 4001 2345"), row(2, 1, "+642040012345"),
            row(3, 2, "020 4001 2345"), row(4, 2, "+442040012345"),
            row(5, 3, "020 4001 2345"), row(6, 3, "+442040012345"),
        )
        for (selection in listOf(sims, sims.reversed())) {
            val regions = selection.subscriptionCountries()
            val (threads, messages) = CarrierSmsHistoryMapper.mapHistory(rows, regionForSubscription = { k -> regions?.get(k) })
            assertEquals(4, threads.size)
            assertEquals(2, messages.getValue("carrier:1|642040012345").size)
            assertEquals(2, messages.getValue("carrier:2|442040012345").size)
            assertEquals(1, messages.getValue("carrier:3|02040012345").size)
            assertEquals(rows.map { it.address }.sorted(), messages.values.flatten().map { it.remoteAddress }.sorted())
            messages.forEach { (key, items) -> items.forEach { assertEquals(key, it.threadKey) } }
        }
        assertEquals(emptyMap<Int, String>(), listOf(sim(1, "NZ"), sim(1, "GB")).subscriptionCountries())
    }

    private fun binding(sub: Int?, iso: String?) = BoundSimLine(
        SimLineDescriptor(CallLineId.Sim("test", "phone", "id${sub ?: "x"}", 0), 0, "test", homeCountry = iso),
        "handle${sub ?: "x"}", sub,
    )

    @Test fun subscriptionCountriesReducesCompleteInventoryToDistinctCountries() {
        assertEquals(mapOf(1 to "CA", 2 to "IN"), listOf(binding(1, "CA"), binding(2, "IN")).subscriptionCountries())
    }

    @Test fun subscriptionCountriesFailsClosedWhenAnyCountryIsUnreadable() {
        // #958: a partial inventory must not drop the unreadable second country and
        // leave CA alone accepted; any unreadable country cancels the whole lookup.
        assertNull(listOf(binding(1, "CA"), binding(2, null)).subscriptionCountries())
        assertNull(listOf(binding(1, null), binding(2, "IN")).subscriptionCountries())
    }

    @Test fun subscriptionCountriesFailsClosedWhenAnySubscriptionIdIsMissing() {
        // A missing subscription id is incomplete coverage: fail closed.
        assertNull(listOf(binding(1, "CA"), binding(null, "IN")).subscriptionCountries())
        assertNull(listOf(binding(null, "CA"), binding(2, "IN")).subscriptionCountries())
    }

    @Test fun subscriptionCountriesBlankCountryIsIncomplete() {
        assertNull(listOf(binding(1, "CA"), binding(2, " ")).subscriptionCountries())
    }

    @Test fun knownSubscriptionCountriesKeepsUsableLinesButNotAsCompleteCoverage() {
        val partial = listOf(binding(1, "CA"), binding(2, null))
        assertNull("complete-coverage gate must fail closed", partial.subscriptionCountries())
        assertEquals(mapOf(1 to "CA"), partial.knownSubscriptionCountries())
    }

    @Test fun sameSuffixOrUnattributedDigitsNeverLendAName() {
        for ((contact, caller) in listOf(
            "+442070000001" to "+443070000001",
            "+442070000001" to "+332070000001",
            "0700000001" to "+442070000001",
            "sip:02070000001@example.org" to "+442070000001",
            "447700900123" to "+447700900123"
        )) {
            val row = UnifiedCallRecord(
                uniqueKey = "row", transportType = CallTransportType.CELLULAR, lineId = null, lineLabel = "SIM",
                remoteNumber = caller, remoteName = caller, nameSource = CallerNameSource.NUMBER,
                direction = CallDirection.INCOMING, timestampMs = 1L, durationSec = 0L,
            )
            val unknown = buildContactNameLookup(sequenceOf(contact to "Other"))
            if (contact != "447700900123") assertEquals(contact, row, applyContactName(row, unknown))
            val lookup = buildContactNameLookup(sequenceOf(contact to "Other"), "GB")
            assertEquals(contact, row, applyContactName(row, lookup, "GB"))
        }
    }

    @Test fun ambiguousBareAndNanpShapesDoNotStealInternationalThreads() {
        fun key(address: String) = CarrierSmsHistoryMapper.carrierThreadKey(1, address, "GB")
        assertNotEquals(key("447700900123"), key("+447700900123"))
        assertNotEquals(key("2025550100"), key("+12025550100"))
        assertNotEquals(key("Auth02070000001"), key("+442070000001"))
        assertNotEquals(key("sip:02070000001@example.org"), key("+442070000001"))
        assertNotEquals(key("12345"), key("012345"))
        assertEquals(key("07700 900123"), key("+447700900123"))
        assertNotEquals(key("07700 900123"), CarrierSmsHistoryMapper.carrierThreadKey(2, "+447700900123", "GB"))
    }
}
