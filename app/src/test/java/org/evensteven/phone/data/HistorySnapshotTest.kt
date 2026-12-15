package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Test

class HistorySnapshotTest {
    private val sip = UnifiedCallRecord(
        uniqueKey = "sip", transportType = CallTransportType.SIP, lineId = null,
        lineLabel = "Office", remoteNumber = "101", remoteName = "Stored",
        direction = CallDirection.INCOMING, timestampMs = 1L, durationSec = 5L
    )
    private val cell = sip.copy(
        uniqueKey = "cell", transportType = CallTransportType.CELLULAR,
        remoteName = "Cached", timestampMs = 2L
    )
    private val history = HistorySnapshot(listOf(sip), listOf(cell, sip)) {
        it.copy(remoteName = "From contacts")
    }

    @Test fun contactRevocationDropsLookupNamesWithoutLosingHistory() {
        assertEquals(listOf(cell, sip), history.visible(callLogAccess = true, contactsAccess = false))
        assertEquals(listOf(sip), history.visible(callLogAccess = false, contactsAccess = false))
    }

    @Test fun roleLossLeavesOnlySipEvenWhenMergedListWasTruncated() {
        val truncated = HistorySnapshot(listOf(sip), listOf(cell)) { it.copy(remoteName = "Contact") }
        assertEquals(listOf(sip.copy(remoteName = "Contact")), truncated.visible(false, true))
        assertEquals(listOf(cell.copy(remoteName = "Contact")), truncated.visible(true, true))
    }
}
