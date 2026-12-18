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
        // The contact transform is inlined (exact-key lookup by remote number,
        // upgrade to CONTACT even when the name is unchanged) because
        // UnifiedCallLogRepository stays in :app and :data tests cannot depend
        // on it (#15 rebase onto #293/#294); applyContactName itself remains
        // covered in :app's SystemCallLogMapperTest.
        val lookup = mapOf(cachedCell.remoteNumber to "Cached")
        val snapshot = HistorySnapshot(listOf(sip), listOf(cachedCell)) { record ->
            val resolved = lookup[record.remoteNumber]
            if (!resolved.isNullOrBlank()) {
                record.copy(remoteName = resolved, nameSource = CallerNameSource.CONTACT)
            } else {
                record
            }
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
        assertEquals(listOf(sip), truncated.visible(false, false))
        assertEquals(listOf(cell.copy(remoteName = "Contact")), truncated.visible(true, true))
    }

    // #34 step 4 preserve-half matrix over HistoryPublication: `previous` models
    // the UI state a refresh publishes over — empty on cold start, the
    // synchronously SIP-filtered list on warm role loss, full history while
    // access is held. SIP rows must stay visible without READ_CALL_LOG in
    // every state; cellular rows must not.

    @Test fun noPermissionColdStartShowsSipRows() {
        assertEquals(
            listOf(sip),
            HistoryPublication.visible(emptyList(), listOf(sip), listOf(sip), false, false) { it }
        )
        assertEquals(
            listOf(sip.copy(remoteName = "From contacts")),
            HistoryPublication.visible(emptyList(), listOf(sip), listOf(sip), false, true) {
                it.copy(remoteName = "From contacts")
            }
        )
    }

    @Test fun noPermissionWarmRoleLossKeepsSipRows() {
        // onRoleOrPermissionChanged has already filtered previous to SIP-only.
        assertEquals(
            listOf(sip),
            HistoryPublication.visible(listOf(sip), listOf(sip), listOf(sip), false, false) { it }
        )
    }

    @Test fun noPermissionOrphanSipRowsSurviveAbsentAccount() {
        // Rows outlive account deletion: no account matches this row, yet it
        // must remain visible without call-log access.
        val orphan = sip.copy(uniqueKey = "sip_orphan", lineId = null, lineLabel = "SIP")
        assertEquals(
            listOf(orphan),
            HistoryPublication.visible(emptyList(), listOf(orphan), listOf(orphan), false, true) { it }
        )
    }

    @Test fun noPermissionWithNoSipRowsStaysEmpty() {
        assertEquals(
            emptyList<UnifiedCallRecord>(),
            HistoryPublication.visible(emptyList(), emptyList(), emptyList(), false, false) { it }
        )
        // Warm previous holding only cellular rows + a genuinely empty local
        // store: cellular drops with the permission, nothing replaces it.
        assertEquals(
            emptyList<UnifiedCallRecord>(),
            HistoryPublication.visible(listOf(cell), emptyList(), emptyList(), false, false) { it }
        )
    }

    @Test fun failedSipReadNeverPublishesEmptyOverVisibleSipRows() {
        // Warm role loss: previous is the SIP-filtered list; a failed read
        // (null) retains it instead of publishing "Call history is empty".
        assertEquals(
            listOf(sip),
            HistoryPublication.visible(listOf(sip), null, emptyList(), false, false) { it }
        )
        // Even an unfiltered warm previous drops cellular without access.
        assertEquals(
            listOf(sip),
            HistoryPublication.visible(listOf(cell, sip), null, emptyList(), false, true) { it }
        )
        // With access held, a failed read leaves the last history untouched.
        assertEquals(
            listOf(cell, sip),
            HistoryPublication.visible(listOf(cell, sip), null, emptyList(), true, false) { it }
        )
        // Cold start with a failed read: nothing known yet, stays empty and
        // the next refresh trigger retries.
        assertEquals(
            emptyList<UnifiedCallRecord>(),
            HistoryPublication.visible(emptyList(), null, emptyList(), false, false) { it }
        )
    }

    @Test fun permissionRestoredPublishesMergedAgain() {
        assertEquals(
            listOf(cell, sip),
            HistoryPublication.visible(listOf(sip), listOf(sip), listOf(cell, sip), true, false) { it }
        )
        assertEquals(
            listOf(cell.copy(remoteName = "From contacts"), sip.copy(remoteName = "From contacts")),
            HistoryPublication.visible(listOf(sip), listOf(sip), listOf(cell, sip), true, true) {
                it.copy(remoteName = "From contacts")
            }
        )
    }
}
