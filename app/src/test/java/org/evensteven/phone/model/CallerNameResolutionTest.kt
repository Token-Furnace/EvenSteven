package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure precedence for [resolveCallerName], extracted from the cellular
 * primary/secondary merges in CellularCallManager. Expected names pin the
 * former primary merge exactly, including its trim policy.
 */
class CallerNameResolutionTest {

    @Test
    fun conferenceWinsOverContactNetworkAndNumber() {
        val result = resolveCallerName(
            conference = "Conference (3)",
            contact = "Bob",
            network = "  Alice  ",
            number = "+1555000101",
            fallback = "SIM"
        )

        assertEquals("Conference (3)", result.first)
        assertEquals(CallerNameSource.CONFERENCE, result.second)
    }

    @Test
    fun contactWinsOverNetworkAndNumber() {
        val result = resolveCallerName(
            conference = null,
            contact = "Bob",
            network = "Alice",
            number = "+1555000101",
            fallback = "SIM"
        )

        assertEquals("Bob", result.first)
        assertEquals(CallerNameSource.CONTACT, result.second)
    }

    @Test
    fun contactReturnedUntrimmedWhenNonBlank() {
        // Both former merges returned a non-blank contact name as-is.
        val result = resolveCallerName(
            conference = null,
            contact = "  Bob  ",
            network = "Alice",
            number = "+1555000101",
            fallback = "SIM"
        )

        assertEquals("  Bob  ", result.first)
        assertEquals(CallerNameSource.CONTACT, result.second)
    }

    @Test
    fun blankContactFallsThroughToNetwork() {
        // A blank contact name (even when a photo exists, which is assigned
        // outside this predicate) does not win the name.
        val result = resolveCallerName(
            conference = null,
            contact = "",
            network = "Alice",
            number = "+1555000101",
            fallback = "SIM"
        )

        assertEquals("Alice", result.first)
        assertEquals(CallerNameSource.NETWORK, result.second)
    }

    @Test
    fun whitespaceContactFallsThroughToNumber() {
        val result = resolveCallerName(
            conference = null,
            contact = "   ",
            network = null,
            number = "+1555000101",
            fallback = "SIM"
        )

        assertEquals("+1555000101", result.first)
        assertEquals(CallerNameSource.NUMBER, result.second)
    }

    @Test
    fun networkIsTrimmedAndWinsOverNumber() {
        // Unified policy is the former primary merge: CNAP was trimmed there
        // but returned untrimmed by the former secondary merge.
        val result = resolveCallerName(
            conference = null,
            contact = null,
            network = "  Alice  ",
            number = "+1555000101",
            fallback = "SIM"
        )

        assertEquals("Alice", result.first)
        assertEquals(CallerNameSource.NETWORK, result.second)
    }

    @Test
    fun whitespaceOnlyNetworkFallsThroughToNumber() {
        val result = resolveCallerName(
            conference = null,
            contact = null,
            network = "   ",
            number = "+1555000101",
            fallback = "SIM"
        )

        assertEquals("+1555000101", result.first)
        assertEquals(CallerNameSource.NUMBER, result.second)
    }

    @Test
    fun nullNetworkFallsThroughToNumber() {
        val result = resolveCallerName(
            conference = null,
            contact = null,
            network = null,
            number = "+1555000101",
            fallback = "SIM"
        )

        assertEquals("+1555000101", result.first)
        assertEquals(CallerNameSource.NUMBER, result.second)
    }

    @Test
    fun numberReturnedUntrimmedWhenNonBlank() {
        // Both former merges returned a non-blank number as-is.
        val result = resolveCallerName(
            conference = null,
            contact = null,
            network = null,
            number = "  +1555000101  ",
            fallback = "SIM"
        )

        assertEquals("  +1555000101  ", result.first)
        assertEquals(CallerNameSource.NUMBER, result.second)
    }

    @Test
    fun allEmptyReturnsFallbackWithUnknown() {
        val result = resolveCallerName(
            conference = null,
            contact = null,
            network = null,
            number = "",
            fallback = "SIM"
        )

        assertEquals("SIM", result.first)
        assertEquals(CallerNameSource.UNKNOWN, result.second)
    }

    @Test
    fun blankNumberReturnsFallbackWithUnknown() {
        val result = resolveCallerName(
            conference = null,
            contact = "",
            network = "   ",
            number = "   ",
            fallback = "SIM"
        )

        assertEquals("SIM", result.first)
        assertEquals(CallerNameSource.UNKNOWN, result.second)
    }

    @Test
    fun unifiedCallInfoDefaultsToUnknownNameSource() {
        val call = UnifiedCallInfo(
            callId = "cell-1",
            transportType = CallTransportType.CELLULAR,
            lineId = null,
            lineLabel = "Personal SIM",
            remoteNumber = "+1555000102",
            remoteName = "Cell Remote",
            isIncoming = false
        )

        assertEquals(CallerNameSource.UNKNOWN, call.nameSource)
    }

    @Test
    fun secondaryCallInfoDefaultsToUnknownNameSource() {
        val call = SecondaryCallInfo(
            callId = "cell-2",
            transportType = CallTransportType.CELLULAR,
            remoteName = "Cell Remote",
            remoteNumber = "+1555000102",
            phase = CallPhase.ACTIVE,
            lineLabel = "Personal SIM"
        )

        assertEquals(CallerNameSource.UNKNOWN, call.nameSource)
    }

    @Test
    fun unifiedCallRecordDefaultsToUnknownNameSource() {
        val record = UnifiedCallRecord(
            uniqueKey = "cell_1",
            transportType = CallTransportType.CELLULAR,
            lineId = null,
            lineLabel = "Personal SIM",
            remoteNumber = "+1555000102",
            remoteName = "Cell Remote",
            direction = CallDirection.INCOMING,
            timestampMs = 1L,
            durationSec = 5L
        )

        assertEquals(CallerNameSource.UNKNOWN, record.nameSource)
    }
}
