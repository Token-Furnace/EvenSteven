package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallIdentityMatcherTest {

    private fun contact(id: String, name: String, number: String) =
        DeviceContact(id = id, name = name, number = number)

    private fun recent(number: String) = UnifiedCallRecord(
        uniqueKey = number,
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM",
        remoteNumber = number,
        remoteName = "",
        direction = CallDirection.INCOMING,
        timestampMs = 0L,
        durationSec = 0L,
    )

    @Test
    fun unrelatedInternationalNumbersSharingASuffixDoNotMatch() {
        assertFalse(CallIdentityMatcher.match("+15550101234", "+25550101234"))
        assertFalse(CallIdentityMatcher.match("+15550101234", "+25550101234", countryCallingCode = "1"))
        assertFalse(CallIdentityMatcher.match("+15550101234", "+15559990101234", countryCallingCode = "1"))
    }

    @Test
    fun shortExtensionsNeverMatchALongerNumber() {
        assertFalse(CallIdentityMatcher.match("1234", "5550101234"))
        assertFalse(CallIdentityMatcher.match("1234", "+15550101234"))
        assertEquals(ContactMatch.None, CallIdentityMatcher.contactFor("5550101234", listOf(contact("1", "Ext", "1234"))))
    }

    @Test
    fun duplicateContactsAreAmbiguousInsteadOfPickingTheFirst() {
        val contacts = listOf(
            contact("1", "Alice", "+15550101234"),
            contact("2", "Alice work", "+15550101234"),
        )

        val match = CallIdentityMatcher.contactFor("+15550101234", contacts)

        assertTrue(match is ContactMatch.Ambiguous)
        assertEquals(2, (match as ContactMatch.Ambiguous).candidates.size)
    }

    @Test
    fun equivalentButDifferentlyFormattedDuplicatesAreAmbiguous() {
        val contacts = listOf(
            contact("1", "Alice mobile", "+1 555 010 1234"),
            contact("2", "Alice home", "(555) 010-1234"),
        )

        // No exact raw match, but both are equivalent with region context.
        val match = CallIdentityMatcher.contactFor("5550101234", contacts, countryCallingCode = "1")

        assertTrue(match is ContactMatch.Ambiguous)
        assertEquals(2, (match as ContactMatch.Ambiguous).candidates.size)
    }

    @Test
    fun equivalentFormattedNumbersMatch() {
        assertTrue(CallIdentityMatcher.match("(555) 010-1234", "555-010-1234"))
        assertTrue(CallIdentityMatcher.match("+1 555 010 1234", "+15550101234"))
    }

    @Test
    fun nationalAndInternationalFormsNeedRegionContext() {
        assertFalse(CallIdentityMatcher.match("5550101234", "+15550101234"))
        assertTrue(CallIdentityMatcher.match("5550101234", "+15550101234", countryCallingCode = "1"))
        assertFalse(CallIdentityMatcher.match("5550101234", "+15550101234", countryCallingCode = "44"))
    }

    @Test
    fun numericSipUsernamesStaySipIdentities() {
        assertTrue(CallIdentityMatcher.match("1234@pbx.example", "sip:1234@PBX.example;transport=tcp"))
        assertFalse(CallIdentityMatcher.match("1234@pbx.example", "1234"))
        assertFalse(CallIdentityMatcher.match("1234@pbx.example", "+15550101234"))
    }

    @Test
    fun sipAddressIsNeverJoinedToACellularNumberByDigits() {
        assertFalse(CallIdentityMatcher.match("sip:5550101234@pbx.example", "+15550101234"))
        assertFalse(CallIdentityMatcher.match("sip:5550101234@pbx.example", "5550101234"))
    }

    @Test
    fun exactIdentityIsPreferredOverEquivalence() {
        val contacts = listOf(
            contact("1", "Equivalent", "(555) 010-1234"),
            contact("2", "Exact", "5550101234"),
        )

        val match = CallIdentityMatcher.contactFor("5550101234", contacts)

        assertTrue(match is ContactMatch.Unique)
        assertEquals("2", (match as ContactMatch.Unique).contact.id)
    }

    @Test
    fun contactCardSelectionNeverAttachesAStranger() {
        val contacts = listOf(contact("1", "Alice", "+15550101234"))

        assertEquals(ContactMatch.None, CallIdentityMatcher.contactFor("+15550009999", contacts))
        assertTrue(CallIdentityMatcher.contactFor("+15550101234", contacts) is ContactMatch.Unique)
    }

    @Test
    fun historyKeepsOnlyGenuineMatchesAndAtMostThreeCalls() {
        val contactNumber = "+15550101234"
        val calls = listOf(
            recent("+15550101234"),   // genuine
            recent("5550101234"),     // national form: no region context here -> not joined
            recent("+15550009999"),   // stranger sharing no suffix
            recent("+15550101234"),   // genuine
            recent("+15550101234"),   // genuine
            recent("+15550101234"),   // genuine, beyond the three
        )

        val history = CallIdentityMatcher.historyFor(contactNumber, calls)

        assertEquals(3, history.size)
        assertTrue(history.all { it.remoteNumber == contactNumber })
    }

    @Test
    fun historyWithRegionContextMatchesTheNationalForm() {
        val calls = listOf(recent("5550101234"), recent("+15550009999"))

        val history = CallIdentityMatcher.historyFor("+15550101234", calls, countryCallingCode = "1")

        assertEquals(1, history.size)
        assertEquals("5550101234", history.single().remoteNumber)
    }

    @Test
    fun emptyOrGarbageAddressesNeverMatch() {
        assertFalse(CallIdentityMatcher.match("", ""))
        assertFalse(CallIdentityMatcher.match("+15550101234", "not a number"))
        assertEquals(ContactMatch.None, CallIdentityMatcher.contactFor("", listOf(contact("1", "A", ""))))
    }

    @Test fun serviceCodesAndMixedLabelsAreNotPhoneIdentities() {
        assertFalse(CallIdentityMatcher.match("Room 123", "123"))
        assertFalse(CallIdentityMatcher.match("*123#", "123"))
        assertFalse(CallIdentityMatcher.match("sip:Alice@example.com", "sip:alice@example.com"))
        assertTrue(CallIdentityMatcher.match("+𝟟-٨", "+78"))
    }

    @Test fun identicalBareExtensionIsNotACellularContact() {
        val phone = recent("601")
        val sip = phone.copy(transportType = CallTransportType.SIP, uniqueKey = "sip-601")
        val person = contact("1", "Office", "601")
        assertEquals(ContactMatch.None, CallIdentityMatcher.contactFor(sip, listOf(person)))
        assertEquals(listOf(phone), CallIdentityMatcher.historyFor("601", listOf(phone, sip)))
        assertEquals(listOf(sip), CallIdentityMatcher.historyFor("601", listOf(phone, sip), source = sip))
    }
}
