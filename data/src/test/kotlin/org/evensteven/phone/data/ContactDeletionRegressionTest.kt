package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.resolveCallerName
import org.evensteven.phone.model.CallerPresentation
import org.evensteven.phone.model.presentationAllowsIdentity
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #37 regression suite: contact-deletion run & local-only caller_labels.
 *
 * Pure-JVM, no Robolectric/Android framework. Exercises the exact pure-Kotlin
 * resolver/formatter/guard classes from `es-e2ee04e4/` with fake contact stores,
 * citing `file:line` references in comments.
 *
 * Coverage:
 *   1. Contact exists      -> resolves local contact display name (CONTACT source).
 *   2. Contact deleted     -> drops stale contact name, falls back truthfully to
 *                             raw number / withheld-unavailable label, ZERO stale
 *                             PII cached across calls.
 *   3. Contact renamed     -> reflects new local label.
 *   4. Duplicate/multi-row -> deterministic single identity (canonical key, first
 *                             hit wins).
 *   5. Local-only invariant -> zero outbound network lookup when contact absent/
 *                             deleted or presentation blocks lookup.
 */
class ContactDeletionRegressionTest {

    // ------------------------------------------------------------------
    // #37 R1 - Contact exists -> resolves local contact display name
    // ------------------------------------------------------------------

    @Test
    fun contactExistsResolvesLocalDisplayName() {
        // file:line es-e2ee04e4/data/src/main/kotlin/org/evensteven/phone/data/CallHistoryJoin.kt:69
        val record = UnifiedCallRecord(
            uniqueKey = "sip_1",
            transportType = CallTransportType.SIP,
            lineId = null,
            lineLabel = "PBX",
            remoteNumber = "+1555000101",
            remoteName = "+1555000101",
            direction = CallDirection.INCOMING,
            timestampMs = 1L,
            durationSec = 0L,
        )
        val key = canonicalFavoriteNumber("+1555000101") // "1555000101"
        val upgraded = applyContactName(record, mapOf(key to "Alice"))

        assertEquals("Alice", upgraded.remoteName)
        assertEquals(CallerNameSource.CONTACT, upgraded.nameSource)
        // source record is untouched (applyContactName is a pure copy-on-write upgrade)
        assertEquals("+1555000101", record.remoteName)
    }

    @Test
    fun resolveCallerNameContactWinsOverNumber() {
        // file:line es-e2ee04e4/core-model/src/main/kotlin/org/evensteven/phone/model/CallerNameResolution.kt:9
        val (name, source) = resolveCallerName(
            conference = null,
            contact = "Alice",
            network = null,
            number = "+1555000101",
            fallback = "Unknown",
        )
        assertEquals("Alice", name)
        assertEquals(CallerNameSource.CONTACT, source)
    }

    // ------------------------------------------------------------------
    // #37 R2 - Contact deleted -> drop stale name, fall back to number /
    //        withheld-unavailable label, ZERO stale PII cached
    // ------------------------------------------------------------------

    @Test
    fun contactDeletedFallsBackToRawNumber() {
        // A stored contact-verified row, re-read after the contact was deleted.
        val record = UnifiedCallRecord(
            uniqueKey = "sip_1",
            transportType = CallTransportType.SIP,
            lineId = null,
            lineLabel = "PBX",
            remoteNumber = "+1555000101",
            remoteName = "Alice",
            nameSource = CallerNameSource.CONTACT,
            direction = CallDirection.INCOMING,
            timestampMs = 1L,
            durationSec = 0L,
        )
        // Empty lookup = no judgment possible (e.g. contacts permission not
        // granted): stored provenance kept, nothing invented or stripped.
        val unchanged = applyContactName(record, emptyMap())
        assertEquals(CallerNameSource.CONTACT, unchanged.nameSource)
        assertEquals("Alice", unchanged.remoteName)

        // Non-empty lookup that misses = contact deleted: the stale CONTACT
        // provenance is downgraded truthfully to the raw presented number
        // (NUMBER source), mirroring resolveCallerName below. (Review HOLD
        // #517: the staged suite asserted the stale name survives even a
        // real miss, enshrining deleted-contact provenance as verified.)
        val deleted = applyContactName(record, mapOf("1555000999" to "Someone Else"))
        assertEquals("+1555000101", deleted.remoteName)
        assertEquals(CallerNameSource.NUMBER, deleted.nameSource)

        // Blank contact -> falls through to the raw presented number.
        val (name, source) = resolveCallerName(
            conference = null,
            contact = null,
            network = null,
            number = "+1555000101",
            fallback = "Unknown",
        )
        assertEquals("+1555000101", name)
        assertEquals(CallerNameSource.NUMBER, source)

        // Blank contact AND blank number -> fallback UNKNOWN, never a stale name / no PII.
        val (fallbackName, fallbackSource) = resolveCallerName(
            conference = null,
            contact = "",
            network = null,
            number = "",
            fallback = "Unknown",
        )
        assertEquals("Unknown", fallbackName)
        assertEquals(CallerNameSource.UNKNOWN, fallbackSource)
    }

    @Test
    fun withheldUnavailableCallerHidesNumberAndNeverLooksUp() {
        // file:line es-e2ee04e4/core-model/src/main/kotlin/org/evensteven/phone/model/CallerPresentation.kt:69
        // RESTRICTED / UNAVAILABLE number presentations never allow lookup.
        for (numberPres in listOf(CallerPresentation.RESTRICTED, CallerPresentation.UNAVAILABLE)) {
            val decision = presentationAllowsIdentity(numberPres, CallerPresentation.ALLOWED)
            assertFalse("numberPres=$numberPres must not show number", decision.showNumber)
            assertFalse("numberPres=$numberPres must not allow lookup", decision.allowLookup)
        }

        // SystemCallLogMapper blanks withheld/sentinel rows: no PII surfaced.
        // file:line es-e2ee04e4/data/src/main/kotlin/org/evensteven/phone/data/SystemCallLogMapper.kt:136
        val restricted = SystemCallLogMapper.mapSystemRow(
            systemRow(
                id = 1L,
                type = SystemCallLogMapper.ProviderType.INCOMING,
                cachedName = "Hidden Name",
                numberPresentation = SystemCallLogMapper.Presentation.RESTRICTED,
            ),
            noIdentityLabel = "Unknown",
        )
        assertEquals("", restricted.remoteNumber)
        assertEquals("Unknown", restricted.remoteName)
        assertEquals(CallerNameSource.UNKNOWN, restricted.nameSource)
        assertFalse(SystemCallLogMapper.isEligibleLabelNumber(restricted.remoteNumber))
    }

    // NOTE (cellular landing): the lookup-guard and CallContacts cases from
    // the staged suite live in :telecom-sim (ContactDeletionTelecomTest) —
    // those classes moved modules after the snapshot this suite was cut
    // against, and :data tests cannot see them. Existing telecom-sim
    // CallerIdentityLookupGuardTest/CallContactsTest cover adjacent ground.

    // ------------------------------------------------------------------
    // #37 R3 - Contact renamed -> reflects new local label
    // ------------------------------------------------------------------

    @Test
    fun contactRenamedReflectsNewLocalLabel() {
        val record = UnifiedCallRecord(
            uniqueKey = "sip_1",
            transportType = CallTransportType.SIP,
            lineId = null,
            lineLabel = "PBX",
            remoteNumber = "+1555000101",
            remoteName = "Alice",
            nameSource = CallerNameSource.CONTACT,
            direction = CallDirection.INCOMING,
            timestampMs = 1L,
            durationSec = 0L,
        )
        // file:line CallHistoryJoin.kt:69 - contact name upgrade reflects the rename.
        val renamed = applyContactName(record, mapOf("1555000101" to "Alice A."))
        assertEquals("Alice A.", renamed.remoteName)
        assertEquals(CallerNameSource.CONTACT, renamed.nameSource)

        // file:line CallHistoryJoin.kt:50 - personal caller label is independent
        // of remoteName/nameSource; a rename never clobbers the label.
        val labelled = applyPersonalLabel(renamed, mapOf("1555000101" to "Work"))
        assertEquals("Work", labelled.personalLabel)
        assertEquals("Alice A.", labelled.remoteName) // label never overwrites name
        assertEquals(CallerNameSource.CONTACT, labelled.nameSource)
    }

    // ------------------------------------------------------------------
    // #37 R4 - Duplicate/multi-row lookup -> deterministic single identity
    // ------------------------------------------------------------------

    @Test
    fun duplicateMultiRowLookupResolvesSingleIdentity() {
        // file:line CallHistoryJoin.kt:10 - canonicalFavoriteNumber normalizes all
        // presentations of one number to a single key; buildContactNameLookup uses
        // putIfAbsent so the first row wins deterministically.
        assertEquals("1555000101", canonicalFavoriteNumber("+1 (555) 000-101"))
        assertEquals("1555000101", canonicalFavoriteNumber("1555000101"))
        assertEquals("1555000101", canonicalFavoriteNumber("1-555-000-101"))
        assertEquals("1555000101", canonicalFavoriteNumber("+1555000101"))
        assertEquals("1555000101", canonicalFavoriteNumber("  1555000101  "))
        // SIP address canonicalization.
        assertEquals("bob@pbx.example", canonicalFavoriteNumber("sip:BOB@pbx.example"))

        // callerLabelKey reuses canonicalFavoriteNumber -> one shared key space.
        // file:line CallHistoryJoin.kt:37
        assertEquals(
            canonicalFavoriteNumber("+1 (555) 000-101"),
            callerLabelKey("+1555000101"),
        )

        // Duplicate rows resolving to the same contact yield one deterministic
        // identity regardless of row order (first stored name wins).
        val byExact = applyContactName(
            record("+1555000101"),
            mapOf("1555000101" to "Alice"),
        )
        val byDigits = applyContactName(
            record("+1 (555) 000-101"),
            mapOf("1555000101" to "Alice"),
        )
        assertSame(byExact.remoteName, byDigits.remoteName)
        assertEquals("Alice", byExact.remoteName)
        assertEquals("Alice", byDigits.remoteName)
        assertEquals(CallerNameSource.CONTACT, byExact.nameSource)
        assertEquals(CallerNameSource.CONTACT, byDigits.nameSource)
    }

    @Test
    fun duplicateLookupFirstHitWinsDeterministically() {
        // Real production builder (extracted to :data per #517 HOLD): two
        // candidate names for the same canonical key, first provider row
        // wins via putIfAbsent — a regression in the builder loop fails here.
        val firstWins = buildContactNameLookup(
            sequenceOf(
                "1555000101" to "Alice",
                "1555000101" to "Alice Duplicate",
                "+1 (555) 000-101" to "Formatted Alice",
            ),
        )
        assertEquals("Alice", firstWins["1555000101"])
        assertEquals(null, firstWins["s:555000101"]) // #1458 no suffix-only contact alias

        val record = record("1555000101")
        assertEquals("Alice", applyContactName(record, firstWins).remoteName)
        assertEquals(CallerNameSource.CONTACT, applyContactName(record, firstWins).nameSource)
    }

    // ------------------------------------------------------------------
    // #37 R5 - Local-only invariant: zero outbound network lookup when absent/deleted
    // ------------------------------------------------------------------

    @Test
    fun localOnlyInvariantZeroNetworkLookupWhenContactAbsent() {
        // file:line CallerPresentation.kt:69 - allowLookup is true ONLY when the
        // number presentation is ALLOWED; restricted/unavailable/unknown/payphone
        // never trigger a contact lookup (zero outbound network triggers).
        for (numberPres in CallerPresentation.entries) {
            val allowsLookup = presentationAllowsIdentity(
                numberPres, CallerPresentation.ALLOWED,
            ).allowLookup
            assertEquals(
                "allowLookup must be true only for ALLOWED number presentation ($numberPres)",
                numberPres == CallerPresentation.ALLOWED,
                allowsLookup,
            )
        }

        // Boundary (review HOLD #517): the production traversal is
        // presentationAllowsIdentity (asserted above, real code) feeding
        // CallerIdentityLookupGuard.shouldApplyLookupResult — pinned in
        // :telecom-sim ContactDeletionTelecomTest
        // (lookupGateFollowsPresentationAllowLookup), where the guard
        // lives. The staged suite's self-called fake counter was circular
        // and is removed; zero-lookup behavior is asserted at the real
        // gate instead.
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun systemRow(
        id: Long,
        type: Int,
        durationSec: Long = 30L,
        cachedName: String = "",
        number: String = "+15550100",
        numberPresentation: Int = SystemCallLogMapper.Presentation.ALLOWED,
    ) = SystemCallLogRow(
        systemCallLogId = id,
        number = number,
        cachedName = cachedName,
        providerType = type,
        timestampMs = 1_700_000_000_000L + id,
        durationSec = durationSec,
        lineId = null,
        lineLabel = "SIM 1",
        numberPresentation = numberPresentation,
    )

    private fun record(remoteNumber: String) = UnifiedCallRecord(
        uniqueKey = "sip_x",
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "PBX",
        remoteNumber = remoteNumber,
        remoteName = remoteNumber,
        direction = CallDirection.INCOMING,
        timestampMs = 1L,
        durationSec = 0L,
    )
}
