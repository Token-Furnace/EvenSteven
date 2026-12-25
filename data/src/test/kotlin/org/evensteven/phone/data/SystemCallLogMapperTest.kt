package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallTransportType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure mapper tests for issue #34: a mixed provider row matrix must keep
 * blocked, rejected, missed, answered and unknown dispositions distinct,
 * legacy SIP rows must still decode, and role loss must keep dropping
 * cellular rows while preserving SIP history.
 */
class SystemCallLogMapperTest {

    private fun systemRow(
        id: Long,
        type: Int,
        durationSec: Long = 30L,
        cachedName: String = "",
        number: String = "+15550100",
        numberPresentation: Int = SystemCallLogMapper.Presentation.ALLOWED
    ) = SystemCallLogRow(
        systemCallLogId = id,
        number = number,
        cachedName = cachedName,
        providerType = type,
        timestampMs = 1_700_000_000_000L + id,
        durationSec = durationSec,
        lineId = null,
        lineLabel = "SIM 1",
        numberPresentation = numberPresentation
    )

    private fun mapped(type: Int, durationSec: Long = 30L) =
        SystemCallLogMapper.mapSystemRow(
            systemRow(1L, type, durationSec),
            noIdentityLabel = "Unknown"
        )

    @Test
    fun mixedProviderRowsKeepEveryOutcomeDistinct() {
        // One mixed cursor: blocked, rejected, missed, an unsupported type and
        // a zero-duration incoming row the provider still recorded as answered.
        val rows = listOf(
            systemRow(1L, SystemCallLogMapper.ProviderType.BLOCKED),
            systemRow(2L, SystemCallLogMapper.ProviderType.REJECTED),
            systemRow(3L, SystemCallLogMapper.ProviderType.MISSED),
            systemRow(4L, 999),
            systemRow(5L, SystemCallLogMapper.ProviderType.INCOMING, durationSec = 0L)
        )

        val mapped = rows.map {
            SystemCallLogMapper.mapSystemRow(it, noIdentityLabel = "Unknown")
        }

        assertEquals(
            listOf(
                CallDirection.BLOCKED to CallOutcome.BLOCKED,
                CallDirection.REJECTED to CallOutcome.REJECTED,
                CallDirection.MISSED to CallOutcome.MISSED,
                CallDirection.UNKNOWN to CallOutcome.UNKNOWN,
                CallDirection.INCOMING to CallOutcome.ANSWERED
            ),
            mapped.map { it.direction to it.outcome }
        )
        // The three dispositions the Recents list used to conflate stay apart.
        assertNotEquals(mapped[0].outcome, mapped[1].outcome)
        assertNotEquals(mapped[0].outcome, mapped[2].outcome)
        assertNotEquals(mapped[1].outcome, mapped[2].outcome)
    }

    @Test
    fun zeroDurationAnsweredRecordIsNeverReclassifiedAsMissed() {
        val record = mapped(SystemCallLogMapper.ProviderType.INCOMING, durationSec = 0L)

        assertEquals(CallDirection.INCOMING, record.direction)
        assertEquals(CallOutcome.ANSWERED, record.outcome)
        assertEquals(0L, record.durationSec)
    }

    @Test
    fun unsupportedProviderTypeDoesNotInventAnOutgoingOrMissedOutcome() {
        val record = mapped(Int.MAX_VALUE)

        assertEquals(CallDirection.UNKNOWN, record.direction)
        assertEquals(CallOutcome.UNKNOWN, record.outcome)
    }

    @Test
    fun outcomeIsDerivedFromProviderTypeOnlyAndKeepsExistingDirectionValues() {
        assertEquals(CallOutcome.ANSWERED, mapped(SystemCallLogMapper.ProviderType.OUTGOING).outcome)
        assertEquals(
            CallDirection.ANSWERED_ELSEWHERE,
            mapped(SystemCallLogMapper.ProviderType.ANSWERED_EXTERNALLY).direction
        )
        assertEquals(
            CallOutcome.ANSWERED,
            mapped(SystemCallLogMapper.ProviderType.ANSWERED_EXTERNALLY).outcome
        )
        // Voicemail has no answered/missed provider disposition here.
        assertEquals(CallDirection.VOICEMAIL, mapped(SystemCallLogMapper.ProviderType.VOICEMAIL).direction)
        assertEquals(CallOutcome.UNKNOWN, mapped(SystemCallLogMapper.ProviderType.VOICEMAIL).outcome)
    }

    @Test
    fun systemRowMappingPreservesIdsNamesAndLine() {
        val record = SystemCallLogMapper.mapSystemRow(
            systemRow(42L, SystemCallLogMapper.ProviderType.BLOCKED, cachedName = "Cached"),
            noIdentityLabel = "Unknown"
        )

        assertEquals("cell_42", record.uniqueKey)
        assertEquals(42L, record.systemCallLogId)
        assertEquals(CallTransportType.CELLULAR, record.transportType)
        assertEquals("Cached", record.remoteName)
        assertEquals("SIM 1", record.lineLabel)
        // Issue #37 step 1: a provider cached name is system-cached, never
        // presented downstream as contact-verified.
        assertEquals(CallerNameSource.SYSTEM_CACHED, record.nameSource)
    }

    @Test
    fun systemRowNameSourceMatrixNumberAndUnknown() {
        val numberOnly = SystemCallLogMapper.mapSystemRow(
            systemRow(43L, SystemCallLogMapper.ProviderType.INCOMING, cachedName = ""),
            noIdentityLabel = "Unknown"
        )
        assertEquals("+15550100", numberOnly.remoteName)
        assertEquals(CallerNameSource.NUMBER, numberOnly.nameSource)

        val blankBoth = SystemCallLogMapper.mapSystemRow(
            SystemCallLogRow(
                systemCallLogId = 44L,
                number = "",
                cachedName = "",
                providerType = SystemCallLogMapper.ProviderType.INCOMING,
                timestampMs = 1_700_000_000_000L,
                durationSec = 0L,
                lineId = null,
                lineLabel = "SIM 1"
            ),
            noIdentityLabel = "Unknown"
        )
        assertEquals("Unknown", blankBoth.remoteName)
        assertEquals(CallerNameSource.UNKNOWN, blankBoth.nameSource)
    }

    @Test
    fun contactUpgradeMarksEqualNameAsContactWithoutChangingName() {
        // Issue #37 step 1: contact name equal to the cached name still
        // upgrades provenance to CONTACT (name string unchanged).
        val cached = SystemCallLogMapper.mapSystemRow(
            systemRow(45L, SystemCallLogMapper.ProviderType.INCOMING, cachedName = "Alice"),
            noIdentityLabel = "Unknown"
        )
        val key = canonicalFavoriteNumber(cached.remoteNumber)
        val equal = applyContactName(cached, mapOf(key to "Alice"))
        assertEquals("Alice", equal.remoteName)
        assertEquals(CallerNameSource.CONTACT, equal.nameSource)

        val renamed = applyContactName(cached, mapOf(key to "Alice A."))
        assertEquals("Alice A.", renamed.remoteName)
        assertEquals(CallerNameSource.CONTACT, renamed.nameSource)

        // No contact hit: provenance stays system-cached.
        val missed = applyContactName(cached, emptyMap())
        assertEquals("Alice", missed.remoteName)
        assertEquals(CallerNameSource.SYSTEM_CACHED, missed.nameSource)
    }

    @Test
    fun legacySipRowDecodesDirectionAndDefaultsOutcome() {
        val record = SystemCallLogMapper.mapSipRow(
            SipCallLogRow(
                id = 7L,
                remoteNumber = "sip:bob@pbx.example",
                remoteName = "",
                accountId = "acct-1",
                storedDirection = "MISSED",
                timestampMs = 123L,
                durationSec = 0L
            ),
            lineLabel = "PBX One"
        )

        assertEquals("sip_7", record.uniqueKey)
        assertEquals(7L, record.localDbId)
        assertEquals(CallTransportType.SIP, record.transportType)
        assertEquals(CallLineId.Sip("acct-1"), record.lineId)
        assertEquals("PBX One", record.lineLabel)
        // Blank stored name keeps the old number fallback.
        assertEquals("sip:bob@pbx.example", record.remoteName)
        assertEquals(CallDirection.MISSED, record.direction)
        // No outcome column exists in SIP history: legacy rows decode defaulted.
        assertEquals(CallOutcome.UNKNOWN, record.outcome)
    }

    @Test
    fun sipRowWithStoredRejectedDirectionDecodesAsDeclined() {
        // #34: SIP rows written after a local decline store REJECTED; decoding
        // must keep that distinct disposition (Recents shows "Declined"),
        // never collapse it into MISSED.
        val record = SystemCallLogMapper.mapSipRow(
            SipCallLogRow(
                id = 9L,
                remoteNumber = "sip:alice@pbx.example",
                remoteName = "Alice",
                accountId = "acct-1",
                storedDirection = "REJECTED",
                timestampMs = 789L,
                durationSec = 0L
            ),
            lineLabel = "PBX One"
        )

        assertEquals(CallDirection.REJECTED, record.direction)
        assertEquals(CallOutcome.UNKNOWN, record.outcome)
        assertEquals(0L, record.durationSec)
    }

    @Test
    fun sipRowOutcomeAndVideoDeriveOnlyFromStoredFacts() {
        // #846: a stored talk duration proves the call connected, so the
        // outcome is ANSWERED at decode; zero duration invents nothing.
        fun sip(durationSec: Long, isVideo: Boolean?) = SystemCallLogMapper.mapSipRow(
            SipCallLogRow(
                id = 11L,
                remoteNumber = "sip:bob@pbx.example",
                remoteName = "Bob",
                accountId = "acct-1",
                storedDirection = "OUTGOING",
                timestampMs = 100L,
                durationSec = durationSec,
                isVideo = isVideo
            ),
            lineLabel = "PBX One"
        )
        assertEquals(CallOutcome.ANSWERED, sip(42L, isVideo = true).outcome)
        assertEquals(true, sip(42L, isVideo = true).videoCall)
        assertEquals(false, sip(42L, isVideo = false).videoCall)
        assertEquals(CallOutcome.ANSWERED, sip(1L, isVideo = null).outcome)
        assertNull(sip(42L, isVideo = null).videoCall)
        // Zero duration: never invent missed/declined/answered.
        assertEquals(CallOutcome.UNKNOWN, sip(0L, isVideo = null).outcome)
        assertEquals(CallOutcome.UNKNOWN, sip(0L, isVideo = false).outcome)
    }

    @Test
    fun sipRowFailedWithDurationNeverRelabelledAnswered() {
        // #846 checker: a connected-then-failed call (signalling lost mid-call)
        // stores FAILED direction with positive duration; its card must never
        // say Answered.
        fun row(dir: String) = SystemCallLogMapper.mapSipRow(
            SipCallLogRow(
                id = 13L,
                remoteNumber = "sip:bob@pbx.example",
                remoteName = "Bob",
                accountId = "acct-1",
                storedDirection = dir,
                timestampMs = 100L,
                durationSec = 42L,
            ),
            lineLabel = "PBX One"
        )
        assertEquals(CallOutcome.UNKNOWN, row("FAILED").outcome)
        assertEquals(CallOutcome.UNKNOWN, row("MISSED").outcome)
        assertEquals(CallOutcome.UNKNOWN, row("REJECTED").outcome)
        assertEquals(CallOutcome.UNKNOWN, row("BLOCKED").outcome)
        // Normal rows keep the derivation.
        assertEquals(CallOutcome.ANSWERED, row("OUTGOING").outcome)
        assertEquals(CallOutcome.ANSWERED, row("INCOMING").outcome)
    }

    @Test
    fun sipRowPreservesStoredNameSourceAndDefaultsUnknown() {
        // #37 slice C: rows written since DB v3 carry their stored source
        // through the mapper unchanged; a stored name alone never upgrades
        // provenance, and the pre-v3 default stays UNKNOWN.
        fun mapped(source: CallerNameSource) = SystemCallLogMapper.mapSipRow(
            SipCallLogRow(
                id = 11L,
                remoteNumber = "sip:alice@pbx.example",
                remoteName = "Alice",
                accountId = "acct-1",
                storedDirection = "INCOMING",
                timestampMs = 1L,
                durationSec = 5L,
                nameSource = source
            ),
            lineLabel = "PBX One"
        )

        assertEquals(CallerNameSource.SIP_FROM, mapped(CallerNameSource.SIP_FROM).nameSource)
        assertEquals("Alice", mapped(CallerNameSource.SIP_FROM).remoteName)
        assertEquals(CallerNameSource.CONTACT, mapped(CallerNameSource.CONTACT).nameSource)
        assertEquals(CallerNameSource.UNKNOWN, mapped(CallerNameSource.UNKNOWN).nameSource)

        // No stored source (pre-v3 construction): UNKNOWN, not inferred.
        val legacy = SystemCallLogMapper.mapSipRow(
            SipCallLogRow(
                id = 12L,
                remoteNumber = "sip:alice@pbx.example",
                remoteName = "Alice",
                accountId = "acct-1",
                storedDirection = "INCOMING",
                timestampMs = 1L,
                durationSec = 5L
            ),
            lineLabel = "PBX One"
        )
        assertEquals(CallerNameSource.UNKNOWN, legacy.nameSource)
        assertEquals("Alice", legacy.remoteName)
    }

    @Test
    fun sipRowWithUnreadableDirectionStillDecodesAsUnknown() {
        val record = SystemCallLogMapper.mapSipRow(
            SipCallLogRow(
                id = 8L,
                remoteNumber = "101",
                remoteName = "Desk",
                accountId = "",
                storedDirection = "not-a-direction",
                timestampMs = 456L,
                durationSec = 9L
            ),
            lineLabel = "SIP"
        )

        assertEquals(CallDirection.UNKNOWN, record.direction)
        // #846: stored duration 9 proves the call connected even though the
        // direction string is unreadable.
        assertEquals(CallOutcome.ANSWERED, record.outcome)
        assertNull(record.lineId)
    }

    @Test
    fun withheldPresentationAndSentinelsHideNumberAndBlockLabelEligibility() {
        // Restricted presentation with a populated provider number: the
        // number and cached name are withheld identity — never surfaced.
        val restricted = SystemCallLogMapper.mapSystemRow(
            systemRow(
                10L, SystemCallLogMapper.ProviderType.INCOMING,
                cachedName = "Hidden Name",
                numberPresentation = SystemCallLogMapper.Presentation.RESTRICTED
            ),
            noIdentityLabel = "Unknown"
        )
        assertEquals("", restricted.remoteNumber)
        assertEquals("Unknown", restricted.remoteName)
        assertEquals(CallerNameSource.UNKNOWN, restricted.nameSource)

        // Sentinel withheld numbers are hidden even under ALLOWED presentation.
        for (sentinel in listOf("-1", "-2", "-3", " -1 ")) {
            val mapped = SystemCallLogMapper.mapSystemRow(
                systemRow(11L, SystemCallLogMapper.ProviderType.MISSED, number = sentinel),
                noIdentityLabel = "Unknown"
            )
            assertEquals("", mapped.remoteNumber)
            assertEquals("Unknown", mapped.remoteName)
        }

        // UNKNOWN presentation fails open: provider number stays visible.
        val unknownPresentation = SystemCallLogMapper.mapSystemRow(
            systemRow(
                12L, SystemCallLogMapper.ProviderType.INCOMING,
                numberPresentation = SystemCallLogMapper.Presentation.UNKNOWN
            ),
            noIdentityLabel = "Unknown"
        )
        assertEquals("+15550100", unknownPresentation.remoteNumber)
        assertEquals(CallerNameSource.NUMBER, unknownPresentation.nameSource)
    }

    @Test
    fun injectedNoIdentityLabelReplacesHardcodedUnknownForEveryHidingPresentation() {
        // Issue #29 AC2: the mapper injects the localized label resolved by
        // :app and never hardcodes display wording. A distinctive sentinel
        // proves the injection reaches every row shape that hides identity.
        val sentinel = "InjectedLabel"
        for (pres in listOf(
            SystemCallLogMapper.Presentation.RESTRICTED,
            SystemCallLogMapper.Presentation.PAYPHONE,
            SystemCallLogMapper.Presentation.UNAVAILABLE,
        )) {
            val record = SystemCallLogMapper.mapSystemRow(
                systemRow(
                    20L + pres, SystemCallLogMapper.ProviderType.INCOMING,
                    cachedName = "Hidden Name",
                    numberPresentation = pres
                ),
                noIdentityLabel = sentinel
            )
            assertEquals("", record.remoteNumber)
            assertEquals(sentinel, record.remoteName)
            assertEquals(CallerNameSource.UNKNOWN, record.nameSource)
        }

        // A genuinely blank row (allowed presentation, no number, no cached
        // name) uses the same injected label; :app resolves it to the
        // localized "Unknown" (history_unknown).
        val blank = SystemCallLogMapper.mapSystemRow(
            SystemCallLogRow(
                systemCallLogId = 29L,
                number = "",
                cachedName = "",
                providerType = SystemCallLogMapper.ProviderType.INCOMING,
                timestampMs = 1_700_000_000_000L,
                durationSec = 0L,
                lineId = null,
                lineLabel = "SIM 1"
            ),
            noIdentityLabel = sentinel
        )
        assertEquals(sentinel, blank.remoteName)
        assertEquals(CallerNameSource.UNKNOWN, blank.nameSource)

        // A visible number never falls back to the injected label.
        val visible = SystemCallLogMapper.mapSystemRow(
            systemRow(30L, SystemCallLogMapper.ProviderType.INCOMING),
            noIdentityLabel = sentinel
        )
        assertEquals("+15550100", visible.remoteName)
        assertEquals(CallerNameSource.NUMBER, visible.nameSource)
    }

    @Test
    fun labelEligibilityRejectsBlankSentinelAndWithheldNumbers() {
        assertTrue(SystemCallLogMapper.isEligibleLabelNumber("+15550100"))
        assertTrue(SystemCallLogMapper.isEligibleLabelNumber("sip:200@pbx.example"))
        assertFalse(SystemCallLogMapper.isEligibleLabelNumber(""))
        assertFalse(SystemCallLogMapper.isEligibleLabelNumber("   "))
        assertFalse(SystemCallLogMapper.isEligibleLabelNumber("-1"))
        assertFalse(SystemCallLogMapper.isEligibleLabelNumber("-2"))
        assertFalse(SystemCallLogMapper.isEligibleLabelNumber("-3"))
    }

    @Test
    fun roleLossDropsCellularRowsButKeepsSipHistoryAndOutcomes() {
        val sip = SystemCallLogMapper.mapSipRow(
            SipCallLogRow(1L, "101", "Desk", "acct", "INCOMING", 1L, 5L),
            lineLabel = "PBX"
        )
        val blocked = SystemCallLogMapper.mapSystemRow(
            systemRow(2L, SystemCallLogMapper.ProviderType.BLOCKED),
            noIdentityLabel = "Unknown"
        )
        val missed = SystemCallLogMapper.mapSystemRow(
            systemRow(3L, SystemCallLogMapper.ProviderType.MISSED),
            noIdentityLabel = "Unknown"
        )
        val snapshot = HistorySnapshot(listOf(sip), listOf(missed, blocked, sip)) { it }

        // Call-log access lost: every cellular row goes, SIP history stays.
        assertEquals(listOf(sip), snapshot.visible(callLogAccess = false, contactsAccess = false))
        // Access kept: outcomes survive publication untouched.
        val visible = snapshot.visible(callLogAccess = true, contactsAccess = false)
        assertEquals(listOf(missed, blocked, sip), visible)
        assertTrue(visible.filter { it.transportType == CallTransportType.CELLULAR }
            .map { it.outcome }
            .containsAll(listOf(CallOutcome.MISSED, CallOutcome.BLOCKED)))
    }

    // ------------------------------------------------------------------
    // #833 cause carry: sip_call_logs.cause decode
    // ------------------------------------------------------------------

    private fun sipRow(cause: String?) = SipCallLogRow(
        id = 7L,
        remoteNumber = "101",
        remoteName = "Desk",
        accountId = "acct",
        storedDirection = "OUTGOING",
        timestampMs = 1L,
        durationSec = 5L,
        nameSource = CallerNameSource.UNKNOWN,
        cause = cause
    )

    @Test
    fun legacyNullCauseKeepsTodayDecodeExactly() {
        // Positional 7-arg construction (pre-#833 callers) still compiles.
        val positional = SystemCallLogMapper.mapSipRow(
            SipCallLogRow(1L, "101", "Desk", "acct", "INCOMING", 1L, 5L),
            lineLabel = "PBX"
        )
        assertEquals(CallDirection.INCOMING, positional.direction)
        // #846: outcome is derived from the stored duration at decode
        // (never serialized); duration 5 proves the call connected.
        assertEquals(CallOutcome.ANSWERED, positional.outcome)
        assertNull(positional.failureFields)
        assertNull(positional.failureVerbatim)
        val legacy = SystemCallLogMapper.mapSipRow(sipRow(null), lineLabel = "PBX")
        assertEquals(CallDirection.OUTGOING, legacy.direction)
        assertEquals(CallOutcome.ANSWERED, legacy.outcome)
        assertNull(legacy.failureFields)
        assertNull(legacy.failureVerbatim)
        assertEquals("sip_7", legacy.uniqueKey)
    }

    @Test
    fun causeJsonDecodesFailureSnapshotAndVerbatim() {
        val json = """{"v":1,"telecomCode":2,"telecomLabel":"Busy","telecomDescription":"d",
            |"telephonyCause":3,"telephonyCauseDefaulted":true,"imsAbsent":false,
            |"sipStatus":486,"sipPhrase":"Busy Here","sipReasonCause":16,
            |"endedAtMs":1700000000000,"failureVerbatim":"Busy"}""".trimMargin()
        val record = SystemCallLogMapper.mapSipRow(sipRow(json), lineLabel = "PBX")
        val fields = checkNotNull(record.failureFields)
        assertEquals(2, fields.telecomCode)
        assertEquals("Busy", fields.telecomLabel)
        assertEquals("d", fields.telecomDescription)
        assertEquals(3, checkNotNull(fields.telephonyCause))
        assertTrue(fields.telephonyCauseDefaulted)
        assertFalse(fields.imsAbsent)
        assertEquals(486, checkNotNull(fields.sipStatus))
        assertEquals("Busy Here", fields.sipPhrase)
        assertEquals(16, checkNotNull(fields.sipReasonCause))
        assertEquals(1700000000000L, fields.endedAtMs)
        assertEquals("Busy", record.failureVerbatim)
        // Outcome derives from stored duration (#846), independent of the
        // cause carry: sipRow duration is 5, so ANSWERED.
        assertEquals(CallOutcome.ANSWERED, record.outcome)
        assertEquals(CallDirection.OUTGOING, record.direction)
    }

    @Test
    fun nullsOmittedCauseJsonDecodesDefaults() {
        val json = """{"v":1,"telecomCode":0}"""
        val record = SystemCallLogMapper.mapSipRow(sipRow(json), lineLabel = "PBX")
        val fields = checkNotNull(record.failureFields)
        assertEquals(0, fields.telecomCode)
        assertNull(fields.telecomLabel)
        assertFalse(fields.telephonyCauseDefaulted)
        assertTrue(fields.imsAbsent)
        assertEquals(0L, fields.endedAtMs)
        assertNull(record.failureVerbatim)
    }

    @Test
    fun unparseableCauseStaysNullFailureFields() {
        val record = SystemCallLogMapper.mapSipRow(sipRow("{not json"), lineLabel = "PBX")
        assertNull(record.failureFields)
        assertNull(record.failureVerbatim)
        // #846 derivation still applies (sipRow duration 5).
        assertEquals(CallOutcome.ANSWERED, record.outcome)
    }
}
