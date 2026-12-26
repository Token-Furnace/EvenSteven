package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInNumberNameTest {
    private fun record(
        number: String,
        line: CallLineId? = LINE_A,
        source: CallerNameSource = CallerNameSource.NUMBER,
        name: String = number,
        transport: CallTransportType = CallTransportType.CELLULAR,
        personalLabel: String? = null,
    ) = UnifiedCallRecord(
        uniqueKey = "test:${line?.storageKey}:$number", transportType = transport, lineId = line,
        lineLabel = "SIM", remoteNumber = number, remoteName = name, nameSource = source,
        direction = CallDirection.INCOMING, timestampMs = 1L, durationSec = 0L,
        personalLabel = personalLabel,
    )

    @Test fun contactWinsAndBuiltInRenamesNumberRow() {
        val key = builtInNumberNameKey(LINE_A, "555-0101")
        val lookup = mapOf(key to "Voicemail")
        val number = applyBuiltInName(record("555-0101"), lookup)
        assertEquals("Voicemail", number.remoteName)
        assertEquals(CallerNameSource.BUILT_IN, number.nameSource)
        val contact = applyBuiltInName(record("555-0101", source = CallerNameSource.CONTACT, name = "Alice"), lookup)
        assertEquals("Alice", contact.remoteName)
        assertEquals(CallerNameSource.CONTACT, contact.nameSource)
    }

    @Test fun lookupIsIsolatedByLineAndWordingIsCallerSupplied() {
        val lookup = mapOf(
            builtInNumberNameKey(LINE_A, "5550101") to "SIM A voicemail",
            builtInNumberNameKey(LINE_A, "5550102") to "Emergency service",
        )
        assertEquals("SIM A voicemail", applyBuiltInName(record("5550101", LINE_A), lookup).remoteName)
        assertEquals("5550101", applyBuiltInName(record("5550101", LINE_B), lookup).remoteName)
        assertEquals("Emergency service", applyBuiltInName(record("5550102"), lookup).remoteName)
    }

    @Test fun formattedNumberResolvesWhenBothSidesUseCanonicalKey() {
        // Made-up number in "+1 555-0101" style; never a real subscriber number.
        val formatted = "+1 555-0101"
        // Production sequence: the prefetch/resolution key is built from the
        // same formatted string, and applyBuiltInName re-canonicalizes the
        // row's remoteNumber, so both sides meet on the digits-only key.
        val lookup = mapOf(builtInNumberNameKey(LINE_A, formatted) to "SIM A formatted")
        assertEquals("SIM A formatted", applyBuiltInName(record(formatted, LINE_A), lookup).remoteName)
        assertEquals("SIM A formatted", applyBuiltInName(record("15550101", LINE_A), lookup).remoteName)
        assertEquals("SIM A formatted", applyBuiltInName(record("1-555-0101", LINE_A), lookup).remoteName)
    }

    @Test fun nullLineFallbackAppliesAcrossLinesButSpecificEntryWins() {
        val number = "5550102"
        val lookup = mapOf(
            builtInNumberNameKey(null, number) to "Emergency wording",
            builtInNumberNameKey(LINE_A, number) to "SIM A wording",
        )
        assertEquals("Emergency wording", applyBuiltInName(record(number, null), lookup).remoteName)
        assertEquals("Emergency wording", applyBuiltInName(record(number, LINE_B), lookup).remoteName)
        assertEquals("SIM A wording", applyBuiltInName(record(number, LINE_A), lookup).remoteName)
    }

    @Test fun builtInOnlyRenamesNumberSourceAndShortCodesAreEligible() {
        val lookup = mapOf(builtInNumberNameKey(LINE_A, "55501") to "Short-code service")
        val cached = record("55501", source = CallerNameSource.SYSTEM_CACHED, name = "Cached name")
        assertEquals(cached, applyBuiltInName(cached, lookup))
        assertTrue(SystemCallLogMapper.isEligibleLabelNumber("55501"))
        assertEquals("Short-code service", applyBuiltInName(record("55501"), lookup).remoteName)
    }

    @Test fun blankSentinelSipAndPersonalLabelArePreserved() {
        val lookup = mapOf(builtInNumberNameKey(LINE_A, "5550101") to "Built in")
        for (number in listOf("", "-2")) {
            val row = record(number, name = "Existing")
            assertEquals(row, applyBuiltInName(row, lookup))
        }
        val sip = record("5550101", transport = CallTransportType.SIP)
        assertEquals(sip, applyBuiltInName(sip, lookup))
        val labeled = record("5550101", personalLabel = "My label")
        val result = applyBuiltInName(labeled, lookup)
        assertEquals("My label", result.personalLabel)
        assertEquals("Built in", result.remoteName)
    }

    companion object {
        private val LINE_A = CallLineId.Sim("test", "Phone", "a", 0)
        private val LINE_B = CallLineId.Sim("test", "Phone", "b", 0)
    }
}
