package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class IdentityBoundaryTest {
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
