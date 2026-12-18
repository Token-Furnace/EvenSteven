package org.evensteven.phone.ui

import org.evensteven.phone.R
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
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
            RecentNameSourceLabel.CONTACT.labelRes
        )
        assertEquals(
            R.string.history_name_source_cached,
            RecentNameSourceLabel.SYSTEM_CACHED.labelRes
        )
        assertTrue(RecentNameSourceLabel.CONTACT.labelRes != RecentNameSourceLabel.SYSTEM_CACHED.labelRes)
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
        // And it reaches TalkBack via the subtitle, not via the title.
        val subtitle = buildRecentSubtitle(
            lineLabel = "SIM 1",
            timeText = "10:00",
            durationSec = 32L,
            sourceLabelWord = "Contact",
            numberAppend = null,
            personalLabelWord = recentPersonalLabel(labeled)
        )
        val description = recentRowContentDescription("Alice", subtitle, "Contact")
        assertEquals("Alice, SIM 1 • Spam? • Contact • 10:00 • 32s", description)
    }

    @Test
    fun talkBackDescriptionContainsSourceWordWhenLabeled() {
        val withSource = recentRowContentDescription(
            title = "Alice",
            subtitle = "SIM 1 • Contact • 10:00 • 32s",
            sourceLabelWord = "Contact"
        )
        assertTrue(withSource.contains("Alice"))
        assertTrue(withSource.contains("Contact"))

        val cached = recentRowContentDescription(
            title = "Alice",
            subtitle = "SIM 1 • Cached name • 10:00",
            sourceLabelWord = "Cached name"
        )
        assertTrue(cached.contains("Cached name"))

        // Source word is appended when the visible subtitle did not carry it.
        val appended = recentRowContentDescription("Alice", "SIM 1 • 10:00", "Contact")
        assertEquals("Alice, SIM 1 • 10:00, Contact", appended)

        // Unlabeled rows: no source word invented.
        val unlabeled = recentRowContentDescription("+15550100", "SIM 1 • 10:00", null)
        assertEquals("+15550100, SIM 1 • 10:00", unlabeled)
        assertFalse(unlabeled.contains("Contact"))
        assertFalse(unlabeled.contains("Cached name"))
    }
}
