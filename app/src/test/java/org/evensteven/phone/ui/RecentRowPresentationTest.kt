package org.evensteven.phone.ui

import org.evensteven.phone.R
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.callDirectionLabelRes
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.callOutcomeLabelRes
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.labelKey
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure mapper tests for issue #37 step 1: Recents rows must distinguish a
 * contact-verified name and a system-cached name from a bare number, the
 * source label wins subtitle space over the appended number, and the
 * TalkBack description always carries the source word when labeled.
 */
class RecentRowPresentationTest {

    private fun record(
        name: String,
        number: String = "+15550100",
        source: CallerNameSource = CallerNameSource.UNKNOWN,
        personalLabel: String? = null
    ) = UnifiedCallRecord(
        uniqueKey = "cell_1",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM 1",
        remoteNumber = number,
        remoteName = name,
        nameSource = source,
        personalLabel = personalLabel,
        direction = CallDirection.INCOMING,
        timestampMs = 1_700_000_000_000L,
        durationSec = 32L
    )

    @Test
    fun sourceLabelMatrixContactAndCachedOnly() {
        assertEquals(
            RecentNameSourceLabel.CONTACT,
            recentNameSourceLabel(CallerNameSource.CONTACT)
        )
        assertEquals(
            RecentNameSourceLabel.SYSTEM_CACHED,
            recentNameSourceLabel(CallerNameSource.SYSTEM_CACHED)
        )
        // NUMBER/UNKNOWN get no badge: the number-as-title is self-evident
        // and UNKNOWN must not invent provenance. Every other source also
        // stays unlabeled until deliberately classified.
        for (source in listOf(
            CallerNameSource.NUMBER,
            CallerNameSource.UNKNOWN,
            CallerNameSource.NETWORK,
            CallerNameSource.SIP_FROM,
            CallerNameSource.CONFERENCE
        )) {
            assertNull("$source must have no Recents source label", recentNameSourceLabel(source))
        }
    }

    @Test
    fun sourceLabelResourcesAreDistinctAndStable() {
        assertEquals(
            R.string.history_name_source_contact,
            RecentNameSourceLabel.CONTACT.stringId
        )
        assertEquals(
            R.string.history_name_source_cached,
            RecentNameSourceLabel.SYSTEM_CACHED.stringId
        )
        assertTrue(RecentNameSourceLabel.CONTACT.stringId != RecentNameSourceLabel.SYSTEM_CACHED.stringId)
    }

    @Test
    fun numberAppendOnlyWhenUnlabeledNamedAndNumberDiffers() {
        // Unlabeled (UNKNOWN) named row: number is appended.
        assertEquals(
            "+15550100",
            recentNumberToAppend(record("Desk", source = CallerNameSource.UNKNOWN))
        )
        // Labeled rows: source label wins, no number append.
        assertNull(recentNumberToAppend(record("Alice", source = CallerNameSource.CONTACT)))
        assertNull(recentNumberToAppend(record("Alice", source = CallerNameSource.SYSTEM_CACHED)))
        // Name already is the number, blank name, or blank number: nothing to add.
        assertNull(recentNumberToAppend(record("+15550100", source = CallerNameSource.NUMBER)))
        assertNull(recentNumberToAppend(record("", source = CallerNameSource.UNKNOWN)))
        assertNull(recentNumberToAppend(record("Desk", number = "", source = CallerNameSource.UNKNOWN)))
    }

    @Test
    fun subtitlePutsSourceSecondAndDropsNumberWhenSourceShown() {
        assertEquals(
            "SIM 1 • Contact • 10:00 • 32s",
            buildRecentSubtitle("SIM 1", "10:00", 32L, "Contact", "+15550100")
        )
        assertEquals(
            "SIM 1 • Cached name • 10:00 • 32s",
            buildRecentSubtitle("SIM 1", "10:00", 32L, "Cached name", "+15550100")
        )
        // No source label: the appended number takes the second segment.
        assertEquals(
            "SIM 1 • +15550100 • 10:00 • 32s",
            buildRecentSubtitle("SIM 1", "10:00", 32L, null, "+15550100")
        )
        // Zero duration stays segment-free, exactly as before this change.
        assertEquals(
            "SIM 1 • 10:00",
            buildRecentSubtitle("SIM 1", "10:00", 0L, null, null)
        )
    }

    // ------------------------------------------------- personal label (#37)

    @Test
    fun personalLabelEligibleOnlyForVisibleNumber() {
        assertTrue(personalLabelEligible(record("Alice")))
        assertTrue(personalLabelEligible(record("Alice", personalLabel = "Spam?")))
        // Blank-number rows never get the label affordance, even with a label set.
        assertFalse(personalLabelEligible(record("Alice", number = "")))
        assertFalse(personalLabelEligible(record("Alice", number = "", personalLabel = "Spam?")))
        assertFalse(personalLabelEligible(record("Alice", number = "   ")))
        // Withheld-number sentinels from any producer are not visible numbers.
        assertFalse(personalLabelEligible(record("Alice", number = "-1")))
        assertFalse(personalLabelEligible(record("Alice", number = "-2", personalLabel = "Spam?")))
        assertNull(recentPersonalLabel(record("Alice", number = "-1", personalLabel = "Spam?")))
    }

    @Test
    fun recentPersonalLabelGatesBlankNumberAndBlankLabel() {
        assertEquals("Spam?", recentPersonalLabel(record("Alice", personalLabel = "Spam?")))
        assertEquals("Spam?", recentPersonalLabel(record("Alice", personalLabel = "  Spam?  ")))
        assertNull(recentPersonalLabel(record("Alice", personalLabel = null)))
        assertNull(recentPersonalLabel(record("Alice", personalLabel = "")))
        assertNull(recentPersonalLabel(record("Alice", personalLabel = "   ")))
        // A stored label on a blank-number row must not surface.
        assertNull(recentPersonalLabel(record("Alice", number = "", personalLabel = "Spam?")))
    }

    @Test
    fun subtitlePutsPersonalLabelBeforeSourceAndSourceStillWinsOverNumber() {
        assertEquals(
            "SIM 1 • Spam? • Contact • 10:00 • 32s",
            buildRecentSubtitle(
                lineLabel = "SIM 1",
                timeText = "10:00",
                durationSec = 32L,
                sourceLabelWord = "Contact",
                numberAppend = "+15550100",
                personalLabelWord = "Spam?"
            )
        )
        // Label without source: label leads, appended number still shows.
        assertEquals(
            "SIM 1 • Spam? • +15550100 • 10:00 • 32s",
            buildRecentSubtitle(
                lineLabel = "SIM 1",
                timeText = "10:00",
                durationSec = 32L,
                sourceLabelWord = null,
                numberAppend = "+15550100",
                personalLabelWord = "Spam?"
            )
        )
        // No label: previous segment order unchanged.
        assertEquals(
            "SIM 1 • Contact • 10:00 • 32s",
            buildRecentSubtitle(
                lineLabel = "SIM 1",
                timeText = "10:00",
                durationSec = 32L,
                sourceLabelWord = "Contact",
                numberAppend = "+15550100",
                personalLabelWord = null
            )
        )
    }

    @Test
    fun personalLabelStaysAnnotationNeverTitle() {
        val labeled = record("Alice", source = CallerNameSource.CONTACT, personalLabel = "Spam?")
        // The label is annotation only: name/source data are untouched.
        assertEquals("Alice", labeled.remoteName)
        assertEquals(CallerNameSource.CONTACT, labeled.nameSource)
        assertEquals("Spam?", recentPersonalLabel(labeled))
    }

    @Test
    fun talkBackDescriptionCarriesNameDirectionResultAndTime() {
        val described = recentRowContentDescription(
            title = "Alice",
            directionWord = "Incoming call",
            resultWord = "Answered",
            timeWord = "5m"
        )
        assertEquals("Alice, Incoming call, Answered, 5m", described)

        // Blank segments drop out; the row stays one description.
        val minimal = recentRowContentDescription("+15550100", "Missed call", null, "Just now")
        assertEquals("+15550100, Missed call, Just now", minimal)

        // Declined rows: direction and result are the same word — say it once.
        val declined = recentRowContentDescription("Alice", "Declined", "Declined", "5m")
        assertEquals("Alice, Declined, 5m", declined)
    }

    @Test
    fun directionWordsAreDistinctPerKind() {
        val words = CallDirection.entries.associateWith { callDirectionLabelRes(it.labelKey) }
        assertEquals(CallDirection.entries.size, words.values.distinct().size)
        assertEquals(R.string.history_declined, callDirectionLabelRes(CallDirection.REJECTED.labelKey))
        assertEquals(R.string.history_missed, callDirectionLabelRes(CallDirection.MISSED.labelKey))
    }

    @Test
    fun resultWordAlwaysWhenOutcomeKnown() {
        assertEquals(
            R.string.recents_result_answered,
            callOutcomeLabelRes(CallOutcome.ANSWERED.labelKey)
        )
        assertEquals(R.string.recents_result_missed, callOutcomeLabelRes(CallOutcome.MISSED.labelKey))
        assertEquals(R.string.history_declined, callOutcomeLabelRes(CallOutcome.REJECTED.labelKey))
        assertEquals(R.string.history_blocked, callOutcomeLabelRes(CallOutcome.BLOCKED.labelKey))
        // Unknown outcome never invents a result; failed waits for #833 (step 2)
        // and is omitted entirely, never mapped to invented wording.
        assertNull(callOutcomeLabelRes(CallOutcome.UNKNOWN.labelKey))
    }

    @Test
    fun countSuffixOnlyWhenSeveral() {
        assertEquals("", recentTimeCountSuffix(null))
        assertEquals("", recentTimeCountSuffix(1))
        assertEquals(" (3)", recentTimeCountSuffix(3))
    }

    @Test
    fun lineIndicatorOnlyWithMoreThanOneLine() {
        assertFalse(recentsShowLineIndicator(0, 0))
        assertFalse(recentsShowLineIndicator(1, 0))
        assertFalse(recentsShowLineIndicator(0, 1))
        assertTrue(recentsShowLineIndicator(1, 1))
        assertTrue(recentsShowLineIndicator(2, 0))
        assertTrue(recentsShowLineIndicator(0, 2))
    }

    // ------------------------------------------------- scroll decision (#837)

    @Test
    fun scrollToTopDecision_prevNull_false() {
        assertFalse(shouldScrollToNewestRow(null, "new_key", 0, 0))
    }

    @Test
    fun scrollToTopDecision_newestNull_false() {
        assertFalse(shouldScrollToNewestRow("old_key", null, 0, 0))
    }

    @Test
    fun scrollToTopDecision_sameKey_false() {
        assertFalse(shouldScrollToNewestRow("same_key", "same_key", 0, 0))
    }

    @Test
    fun scrollToTopDecision_newKeyAtTop_true() {
        assertTrue(shouldScrollToNewestRow("old_key", "new_key", 0, 0))
    }

    @Test
    fun scrollToTopDecision_newKeyScrolledDown_false() {
        // User scrolled down (index >= 1)
        assertFalse(shouldScrollToNewestRow("old_key", "new_key", 1, 0))
        assertFalse(shouldScrollToNewestRow("old_key", "new_key", 2, 0))
        assertFalse(shouldScrollToNewestRow("old_key", "new_key", 5, 0))
    }

    @Test
    fun scrollToTopDecision_newKeyOffsetNonZero_false() {
        // User scrolled by offset but still at first item
        assertFalse(shouldScrollToNewestRow("old_key", "new_key", 0, 5))
        assertFalse(shouldScrollToNewestRow("old_key", "new_key", 0, 1))
        assertFalse(shouldScrollToNewestRow("old_key", "new_key", 0, 100))
    }

    @Test
    fun scrollToTopDecision_emptyToNewKey_false() {
        // Empty list to non-empty: previous is null
        assertFalse(shouldScrollToNewestRow(null, "first_key", 0, 0))
    }

    @Test
    fun relativeTimeBucketsBoundaries() {
        val now = 1_700_000_000_000L
        assertEquals(RecentsTimeBucket.JUST_NOW, recentsTimeBucket(now - 59_999L, now))
        assertEquals(RecentsTimeBucket.MINUTES, recentsTimeBucket(now - 60_000L, now))
        assertEquals(RecentsTimeBucket.MINUTES, recentsTimeBucket(now - 3_599_999L, now))
        assertEquals(RecentsTimeBucket.HOURS, recentsTimeBucket(now - 3_600_000L, now))
        assertEquals(RecentsTimeBucket.HOURS, recentsTimeBucket(now - 86_399_999L, now))
        assertEquals(RecentsTimeBucket.DAYS, recentsTimeBucket(now - 86_400_000L, now))
        assertEquals(RecentsTimeBucket.DAYS, recentsTimeBucket(now - 6L * 86_400_000L - 1L, now))
        assertEquals(RecentsTimeBucket.WEEKS, recentsTimeBucket(now - 7L * 86_400_000L, now))
        assertEquals(RecentsTimeBucket.WEEKS, recentsTimeBucket(now - 27L * 86_400_000L - 1L, now))
        assertEquals(RecentsTimeBucket.OLDER, recentsTimeBucket(now - 28L * 86_400_000L, now))
        assertEquals(1, recentsTimeValue(now - 60_000L, now))
        assertEquals(1, recentsTimeValue(now - 90_000L, now))
        assertEquals(2, recentsTimeValue(now - 120_000L, now))
    }

    // ------------------------------------------------- #833 reason segments

    @Test
    fun subtitleIncludesReasonMainAndReasonCodeBetweenNumberAndTime() {
        assertEquals(
            "SIM 1 • +15550100 • Service Unavailable • SIP 503 • 10:00 • 32s",
            buildRecentSubtitle(
                lineLabel = "SIM 1",
                timeText = "10:00",
                durationSec = 32L,
                sourceLabelWord = null,
                numberAppend = "+15550100",
                reasonMain = "Service Unavailable",
                reasonCode = "SIP 503"
            )
        )
        // Null reason segments are dropped: order unchanged for non-failed rows.
        assertEquals(
            "SIM 1 • +15550100 • 10:00 • 32s",
            buildRecentSubtitle(
                lineLabel = "SIM 1",
                timeText = "10:00",
                durationSec = 32L,
                sourceLabelWord = null,
                numberAppend = "+15550100"
            )
        )
    }

    // --------------------------------------------- #1383 number beneath name

    @Test
    fun recentNumberBeneathNameShowsNumberWhenNamedContact() {
        // Named CONTACT with a real number: show the number beneath the name.
        assertEquals(
            "+15550100",
            recentNumberBeneathName(record("Alice", number = "+15550100", source = CallerNameSource.CONTACT))
        )
        // Independent of nameSource: cached/unknown named rows also show the number.
        assertEquals(
            "+15550100",
            recentNumberBeneathName(record("Alice", number = "+15550100", source = CallerNameSource.SYSTEM_CACHED))
        )
        assertEquals(
            "+15550100",
            recentNumberBeneathName(record("Desk", number = "+15550100", source = CallerNameSource.UNKNOWN))
        )
    }

    @Test
    fun recentNumberBeneathNameNullWhenNameEqualsNumber() {
        assertNull(recentNumberBeneathName(record("+15550100", number = "+15550100", source = CallerNameSource.NUMBER)))
        assertNull(recentNumberBeneathName(record("+15550100", number = "+15550100", source = CallerNameSource.UNKNOWN)))
    }

    @Test
    fun recentNumberBeneathNameNullForBlankNameOrBlankNumber() {
        assertNull(recentNumberBeneathName(record("", number = "+15550100", source = CallerNameSource.UNKNOWN)))
        assertNull(recentNumberBeneathName(record("   ", number = "+15550100", source = CallerNameSource.UNKNOWN)))
        assertNull(recentNumberBeneathName(record("Alice", number = "", source = CallerNameSource.CONTACT)))
        assertNull(recentNumberBeneathName(record("Alice", number = "   ", source = CallerNameSource.CONTACT)))
        assertNull(recentNumberBeneathName(record("", number = "", source = CallerNameSource.UNKNOWN)))
    }

    // --------------------------------------------- #1399 open call card record

    @Test
    fun openCallCardRecordFollowsCurrentListForSelectedKey() {
        // The card was opened with the pre-label snapshot; the current list
        // carries the republished record with the saved label.
        val opened = record("Alice", personalLabel = null)
        val current = listOf(opened.copy(personalLabel = "Workshop van"))
        val resolved = openCallCardRecord(opened, current)
        assertEquals("Workshop van", resolved.personalLabel)
        assertEquals("cell_1", resolved.uniqueKey)
    }

    @Test
    fun openCallCardRecordFollowsCurrentListAfterLabelRemove() {
        val opened = record("Alice", personalLabel = "Workshop van")
        val current = listOf(opened.copy(personalLabel = null))
        val resolved = openCallCardRecord(opened, current)
        assertNull(resolved.personalLabel)
    }

    @Test
    fun openCallCardRecordSelectsByKeyAmongOtherRecords() {
        val opened = record("Alice", personalLabel = null)
        val other = record("Bob").copy(uniqueKey = "cell_2")
        val current = listOf(other, opened.copy(personalLabel = "Workshop van"))
        val resolved = openCallCardRecord(opened, current)
        assertEquals("cell_1", resolved.uniqueKey)
        assertEquals("Workshop van", resolved.personalLabel)
    }

    @Test
    fun openCallCardRecordKeepsSnapshotWhenKeyNotInList() {
        val opened = record("Alice", personalLabel = null).copy(uniqueKey = "call_gone")
        val resolved = openCallCardRecord(opened, emptyList())
        assertEquals("call_gone", resolved.uniqueKey)
        assertNull(resolved.personalLabel)
    }
}
