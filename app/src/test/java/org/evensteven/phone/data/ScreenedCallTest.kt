package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenedCallTest {
    private fun row(at: Long, direction: CallDirection = CallDirection.BLOCKED) = UnifiedCallRecord(
        uniqueKey = "k$at", transportType = CallTransportType.CELLULAR, lineId = null, lineLabel = "SIM",
        remoteNumber = "", remoteName = "", direction = direction, timestampMs = at, durationSec = 0,
    )

    private val screened = listOf(ScreenedCall("CELLULAR", 10_000, "WITHHELD"), ScreenedCall("SIP", 50_000, "FOREIGN"))

    private fun reason(row: UnifiedCallRecord) = withBlockReasons(listOf(row), screened).single().blockReason

    @Test fun `reason goes only to the blocked call it belongs to`() {
        assertEquals("WITHHELD", reason(row(10_400)))
        assertEquals(null, reason(row(13_000)))
        assertEquals(null, reason(row(10_000, CallDirection.MISSED)))
        assertEquals("SIP reason must not reach a SIM row", null, reason(row(50_000)))
    }
}
