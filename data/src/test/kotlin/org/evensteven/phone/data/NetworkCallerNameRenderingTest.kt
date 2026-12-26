package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallerPresentation
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.model.presentationAllowsIdentity
import org.evensteven.phone.model.resolveCallerName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM regression suite for the `CallerNameSource.NETWORK` rendering
 * path (issue #37, "NETWORK rendering decision").
 *
 * Scope and honesty about what is exercised here:
 * - Real `:core-model` policy/resolution: [resolveCallerName] precedence
 *   (CallerNameResolution.kt:16-22) and [presentationAllowsIdentity]
 *   (CallerPresentation.kt:69-78). `resolveCallerName` itself takes no
 *   presentation argument; gating is the caller's documented contract
 *   (CallerPresentation.kt:22-27).
 * - [gatedResolve] below applies that contract exactly as the two real
 *   production callers do: pre-gating in CellularCallManager
 *   (app/.../telecom/CellularCallManager.kt:558-567 primary, :650-659
 *   secondary) and re-enforcement in CellularSnapshotComposer
 *   (app/.../telecom/CellularSnapshotComposer.kt:38-40). When a lookup
 *   is not allowed the manager passes a null contact (cached contact
 *   forgotten, CellularCallManager.kt:549-557), so gated tests pass
 *   `contact = null` in those cases instead of inventing a hit.
 * - Real `:data` history joins: [applyContactName] /
 *   [applyPersonalLabel] (CallHistoryJoin.kt:50-83) and the
 *   presentation-aware [SystemCallLogMapper] projection
 *   (SystemCallLogMapper.kt:136-165).
 *
 * The Android/Compose UI consumers (in-call badge in InCallScreen /
 * InCallLogic, Recents labels in RecentRowPresentation) cannot run on
 * the pure JVM and are already pinned by app tests
 * (InCallRegressionTest caller-source-badge matrix,
 * CellularSnapshotComposerTest, RecentRowPresentationTest); this suite
 * locks the core+data contract those surfaces rely on: NETWORK is
 * never silently promoted to CONTACT, never surfaces past a withheld
 * name presentation, and a personal label is annotation only -- there
 * is no PERSONAL_LABEL CallerNameSource (the 7-value taxonomy pinned
 * at InCallRegressionTest:539; a personal label lives in the separate
 * [UnifiedCallRecord.personalLabel] field, CallRecords.kt:28).
 */
class NetworkCallerNameRenderingTest {

    private fun gatedResolve(
        numberPres: CallerPresentation,
        namePres: CallerPresentation,
        contact: String?,
        network: String?,
        number: String,
    ): Pair<String, CallerNameSource> {
        val decision = presentationAllowsIdentity(numberPres, namePres)
        return resolveCallerName(
            conference = null,
            contact = if (decision.showName) contact else null,
            network = if (decision.showName) network else "",
            number = if (decision.showNumber) number else "",
            fallback = "Unknown",
        )
    }

    private fun networkRecord() = UnifiedCallRecord(
        uniqueKey = "cell_37",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM 1",
        remoteNumber = "+15550100",
        remoteName = "Carrier CNAP",
        nameSource = CallerNameSource.NETWORK,
        direction = CallDirection.INCOMING,
        timestampMs = 1_700_000_000_000L,
        durationSec = 12L,
    )

    // ---------------------------------------------------------------
    // CONTACT strictly beats NETWORK; NETWORK provenance is distinct
    // ---------------------------------------------------------------

    @Test
    fun contactStrictlyBeatsNetworkInResolver() {
        val result = resolveCallerName(
            conference = null,
            contact = "Bob Saved",
            network = "Carrier CNAP",
            number = "+15550100",
            fallback = "Unknown",
        )
        assertEquals("Bob Saved", result.first)
        assertEquals(CallerNameSource.CONTACT, result.second)
    }

    @Test
    fun contactStrictlyBeatsNetworkThroughPresentationGate() {
        val result = gatedResolve(
            numberPres = CallerPresentation.ALLOWED,
            namePres = CallerPresentation.ALLOWED,
            contact = "Bob Saved",
            network = "Carrier CNAP",
            number = "+15550100",
        )
        assertEquals("Bob Saved", result.first)
        assertEquals(CallerNameSource.CONTACT, result.second)
    }

    @Test
    fun networkNameIsTrimmedAndPreservedAsNetworkNotContact() {
        val result = resolveCallerName(
            conference = null,
            contact = null,
            network = "  Carrier CNAP  ",
            number = "+15550100",
            fallback = "Unknown",
        )
        assertEquals("Carrier CNAP", result.first)
        assertEquals(CallerNameSource.NETWORK, result.second)
        assertNotEquals(CallerNameSource.CONTACT, result.second)
    }

    @Test
    fun blankContactDoesNotPromoteNetworkToContact() {
        // A blank contact falls through (CallerNameResolution.kt:17-20);
        // the surviving network string keeps NETWORK provenance.
        val result = resolveCallerName(
            conference = null,
            contact = "   ",
            network = "Carrier CNAP",
            number = "+15550100",
            fallback = "Unknown",
        )
        assertEquals("Carrier CNAP", result.first)
        assertEquals(CallerNameSource.NETWORK, result.second)
    }

    @Test
    fun networkProvenanceIsDistinctFromContactTaxonomy() {
        // No PERSONAL_LABEL source exists: the taxonomy is the 7 values
        // in CallEnums.kt:19-27, and a personal label is a separate
        // UnifiedCallRecord field (CallRecords.kt:28), never a source.
        assertEquals(8, CallerNameSource.entries.size)
        assertTrue(CallerNameSource.entries.none { it.name == "PERSONAL_LABEL" })
        assertNotEquals(CallerNameSource.NETWORK, CallerNameSource.CONTACT)
        assertEquals("NETWORK", CallerNameSource.NETWORK.name)
    }

    // ---------------------------------------------------------------
    // Blank/whitespace NETWORK falls through to NUMBER / UNKNOWN
    // ---------------------------------------------------------------

    @Test
    fun whitespaceOnlyNetworkFallsThroughToNumber() {
        val result = resolveCallerName(
            conference = null,
            contact = null,
            network = "   ",
            number = "+15550100",
            fallback = "Unknown",
        )
        assertEquals("+15550100", result.first)
        assertEquals(CallerNameSource.NUMBER, result.second)
    }

    @Test
    fun emptyNetworkFallsThroughToNumber() {
        val result = resolveCallerName(
            conference = null,
            contact = null,
            network = "",
            number = "+15550100",
            fallback = "Unknown",
        )
        assertEquals("+15550100", result.first)
        assertEquals(CallerNameSource.NUMBER, result.second)
    }

    @Test
    fun nullNetworkFallsThroughToNumber() {
        val result = resolveCallerName(
            conference = null,
            contact = null,
            network = null,
            number = "+15550100",
            fallback = "Unknown",
        )
        assertEquals("+15550100", result.first)
        assertEquals(CallerNameSource.NUMBER, result.second)
    }

    @Test
    fun blankNetworkAndBlankNumberFallThroughToUnknown() {
        val result = resolveCallerName(
            conference = null,
            contact = null,
            network = "   ",
            number = "   ",
            fallback = "Unknown",
        )
        assertEquals("Unknown", result.first)
        assertEquals(CallerNameSource.UNKNOWN, result.second)
    }

    // ---------------------------------------------------------------
    // Withheld name presentation NEVER surfaces a NETWORK name
    // (CallerPresentation.kt:76 -- showName only for ALLOWED/UNKNOWN)
    // ---------------------------------------------------------------

    @Test
    fun restrictedNamePresentationNeverSurfacesNetwork() {
        val result = gatedResolve(
            numberPres = CallerPresentation.ALLOWED,
            namePres = CallerPresentation.RESTRICTED,
            contact = "Bob Saved",
            network = "Carrier CNAP",
            number = "+15550100",
        )
        assertEquals("+15550100", result.first)
        assertEquals(CallerNameSource.NUMBER, result.second)
        assertNotEquals("Carrier CNAP", result.first)
        assertNotEquals(CallerNameSource.NETWORK, result.second)
    }

    @Test
    fun unavailableNamePresentationNeverSurfacesNetwork() {
        val result = gatedResolve(
            numberPres = CallerPresentation.ALLOWED,
            namePres = CallerPresentation.UNAVAILABLE,
            contact = "Bob Saved",
            network = "Carrier CNAP",
            number = "+15550100",
        )
        assertEquals("+15550100", result.first)
        assertEquals(CallerNameSource.NUMBER, result.second)
        assertNotEquals("Carrier CNAP", result.first)
        assertNotEquals(CallerNameSource.NETWORK, result.second)
    }

    @Test
    fun payphoneNamePresentationNeverSurfacesNetwork() {
        val result = gatedResolve(
            numberPres = CallerPresentation.ALLOWED,
            namePres = CallerPresentation.PAYPHONE,
            contact = "Bob Saved",
            network = "Carrier CNAP",
            number = "+15550100",
        )
        assertEquals("+15550100", result.first)
        assertEquals(CallerNameSource.NUMBER, result.second)
        assertNotEquals("Carrier CNAP", result.first)
        assertNotEquals(CallerNameSource.NETWORK, result.second)
    }

    @Test
    fun restrictedNumberAndNameNeverSurfacesNetworkOrNumber() {
        val result = gatedResolve(
            numberPres = CallerPresentation.RESTRICTED,
            namePres = CallerPresentation.RESTRICTED,
            contact = "Bob Saved",
            network = "Carrier CNAP",
            number = "+15550100",
        )
        assertEquals("Unknown", result.first)
        assertEquals(CallerNameSource.UNKNOWN, result.second)
        assertNotEquals("Carrier CNAP", result.first)
    }

    @Test
    fun unavailableNumberAndNameNeverSurfacesNetworkOrNumber() {
        val result = gatedResolve(
            numberPres = CallerPresentation.UNAVAILABLE,
            namePres = CallerPresentation.UNAVAILABLE,
            contact = "Bob Saved",
            network = "Carrier CNAP",
            number = "+15550100",
        )
        assertEquals("Unknown", result.first)
        assertEquals(CallerNameSource.UNKNOWN, result.second)
        assertNotEquals("Carrier CNAP", result.first)
    }

    @Test
    fun unknownNamePresentationFailsOpenAsNetworkNeverAsContact() {
        // UNKNOWN fails open for display (CallerPresentation.kt:66-67,
        // :76) but never allows a lookup (:77, ALLOWED-only). The name
        // that surfaces is still NETWORK, not a promoted CONTACT.
        val decision = presentationAllowsIdentity(
            CallerPresentation.UNKNOWN,
            CallerPresentation.UNKNOWN,
        )
        assertTrue(decision.showName)
        assertTrue(decision.showNumber)
        assertFalse(decision.allowLookup)

        val result = gatedResolve(
            numberPres = CallerPresentation.UNKNOWN,
            namePres = CallerPresentation.UNKNOWN,
            contact = null, // lookup not allowed: manager forgets cache
            network = "Carrier CNAP",
            number = "+15550100",
        )
        assertEquals("Carrier CNAP", result.first)
        assertEquals(CallerNameSource.NETWORK, result.second)
        assertNotEquals(CallerNameSource.CONTACT, result.second)
    }

    @Test
    fun restrictedNumberWithAllowedNameStillSurfacesNetworkAsNetwork() {
        // Withholding the NUMBER does not withhold an ALLOWED name:
        // showName governs the name alone (CallerPresentation.kt:73-76).
        val result = gatedResolve(
            numberPres = CallerPresentation.RESTRICTED,
            namePres = CallerPresentation.ALLOWED,
            contact = null, // lookup not allowed for restricted number
            network = "Carrier CNAP",
            number = "+15550100",
        )
        assertEquals("Carrier CNAP", result.first)
        assertEquals(CallerNameSource.NETWORK, result.second)
        assertNotEquals(CallerNameSource.CONTACT, result.second)
    }

    @Test
    fun withheldHistoryRowNeverSurfacesCachedNameAtAll() {
        // Data-layer mirror: under a hiding presentation the system
        // CallLog projection blanks number + cached name and reports
        // UNKNOWN -- it can never manufacture a NETWORK/CONTACT name
        // (SystemCallLogMapper.kt:143-159).
        for (presentation in listOf(
            SystemCallLogMapper.Presentation.RESTRICTED,
            SystemCallLogMapper.Presentation.UNAVAILABLE,
            SystemCallLogMapper.Presentation.PAYPHONE,
        )) {
            val record = SystemCallLogMapper.mapSystemRow(
                SystemCallLogRow(
                    systemCallLogId = 37L,
                    number = "+15550100",
                    cachedName = "Hidden CNAP",
                    providerType = SystemCallLogMapper.ProviderType.INCOMING,
                    timestampMs = 1_700_000_000_000L,
                    durationSec = 5L,
                    lineId = null,
                    lineLabel = "SIM 1",
                    numberPresentation = presentation,
                ),
                noIdentityLabel = "Unknown",
            )
            assertEquals("", record.remoteNumber)
            assertEquals("Unknown", record.remoteName)
            assertEquals(CallerNameSource.UNKNOWN, record.nameSource)
        }
    }

    // ---------------------------------------------------------------
    // Personal label: annotation only, never a promotion (data join)
    // ---------------------------------------------------------------

    @Test
    fun personalLabelAnnotatesNetworkRecordWithoutChangingNameOrSource() {
        val record = networkRecord()
        val labeled = applyPersonalLabel(
            record,
            mapOf(callerLabelKey(record.remoteNumber) to "Spam?"),
        )
        assertEquals("Spam?", labeled.personalLabel)
        assertEquals("Carrier CNAP", labeled.remoteName)
        assertEquals(CallerNameSource.NETWORK, labeled.nameSource)
        assertNotEquals(CallerNameSource.CONTACT, labeled.nameSource)
    }

    @Test
    fun personalLabelOnContactRecordLeavesContactUntouched() {
        val record = networkRecord().copy(
            remoteName = "Bob Saved",
            nameSource = CallerNameSource.CONTACT,
        )
        val labeled = applyPersonalLabel(
            record,
            mapOf(callerLabelKey(record.remoteNumber) to "Neighbor"),
        )
        assertEquals("Neighbor", labeled.personalLabel)
        assertEquals("Bob Saved", labeled.remoteName)
        assertEquals(CallerNameSource.CONTACT, labeled.nameSource)
    }

    // ---------------------------------------------------------------
    // History contact join: promotion ONLY on a real contact hit
    // (CallHistoryJoin.kt:69-83)
    // ---------------------------------------------------------------

    @Test
    fun contactJoinWithoutHitLeavesNetworkUntouched() {
        val record = networkRecord()
        val missed = applyContactName(record, emptyMap())
        assertEquals("Carrier CNAP", missed.remoteName)
        assertEquals(CallerNameSource.NETWORK, missed.nameSource)
        assertEquals(null, missed.personalLabel)

        val wrongKey = applyContactName(record, mapOf("9999999" to "Bob Saved"))
        assertEquals("Carrier CNAP", wrongKey.remoteName)
        assertEquals(CallerNameSource.NETWORK, wrongKey.nameSource)
    }

    @Test
    fun contactJoinWithBlankHitLeavesNetworkUntouched() {
        val record = networkRecord()
        val key = canonicalFavoriteNumber(record.remoteNumber)
        val blankHit = applyContactName(record, mapOf(key to "   "))
        assertEquals("Carrier CNAP", blankHit.remoteName)
        assertEquals(CallerNameSource.NETWORK, blankHit.nameSource)
    }

    @Test
    fun contactJoinWithRealHitIsTheOnlyPromotionToContact() {
        val record = networkRecord()
        val key = canonicalFavoriteNumber(record.remoteNumber)

        val renamed = applyContactName(record, mapOf(key to "Bob Saved"))
        assertEquals("Bob Saved", renamed.remoteName)
        assertEquals(CallerNameSource.CONTACT, renamed.nameSource)

        // Equal string, real hit: provenance upgrades, name unchanged
        // (CallHistoryJoin.kt:62-67).
        val equal = applyContactName(record, mapOf(key to "Carrier CNAP"))
        assertEquals("Carrier CNAP", equal.remoteName)
        assertEquals(CallerNameSource.CONTACT, equal.nameSource)
    }

    @Test
    fun contactJoinPromotionDoesNotInventPersonalLabel() {
        val record = networkRecord()
        val key = canonicalFavoriteNumber(record.remoteNumber)
        val promoted = applyContactName(record, mapOf(key to "Bob Saved"))
        assertEquals(CallerNameSource.CONTACT, promoted.nameSource)
        assertEquals(null, promoted.personalLabel)
    }
}
