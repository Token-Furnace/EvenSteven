package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallerNameSource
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

    @Test fun equalNameContactUpgradeSurvivesSnapshotAsContact() {
        // Issue #37 step 1 (refreshAll wiring shape): the contact transform
        // upgrades provenance even when the contact name equals the cached
        // name, and revoking contacts access falls back to the raw source.
        val cachedCell = cell.copy(nameSource = CallerNameSource.SYSTEM_CACHED)
        val lookup = mapOf(
            UnifiedCallLogRepository.canonicalFavoriteNumber(cachedCell.remoteNumber) to "Cached"
        )
        val snapshot = HistorySnapshot(listOf(sip), listOf(cachedCell)) {
            UnifiedCallLogRepository.applyContactName(it, lookup)
        }

        val upgraded = snapshot.visible(callLogAccess = true, contactsAccess = true)
        assertEquals("Cached", upgraded.first { it.transportType == CallTransportType.CELLULAR }.remoteName)
        assertEquals(
            CallerNameSource.CONTACT,
            upgraded.first { it.transportType == CallTransportType.CELLULAR }.nameSource
        )

        val raw = snapshot.visible(callLogAccess = true, contactsAccess = false)
        assertEquals(
            CallerNameSource.SYSTEM_CACHED,
            raw.first { it.transportType == CallTransportType.CELLULAR }.nameSource
        )
    }

    @Test fun roleLossLeavesOnlySipEvenWhenMergedListWasTruncated() {
        val truncated = HistorySnapshot(listOf(sip), listOf(cell)) { it.copy(remoteName = "Contact") }
        assertEquals(listOf(sip.copy(remoteName = "Contact")), truncated.visible(false, true))
        assertEquals(listOf(cell.copy(remoteName = "Contact")), truncated.visible(true, true))
    }
}
