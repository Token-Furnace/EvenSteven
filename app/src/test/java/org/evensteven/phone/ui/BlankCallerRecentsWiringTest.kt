package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1404: a caller with neither a display name nor a number must be
 * shown with the existing unknown-caller text (history_unknown) in Recents
 * row-title and CallCardSheet name fallbacks.
 *
 * JVM source pins (precedent: BlankCallerNotificationWiringTest, RecordingWiringTest,
 * SipLineLabelSnapshotWiringTest): the Compose builders need an Android runtime,
 * so the wiring is pinned by exact source-presence assertions on RecentsTab.kt and
 * RecentsCallCardSheet.kt.
 */
class BlankCallerRecentsWiringTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/RecentsTab.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/RecentsTab.kt")
    ).first { it.exists() }.readText()

    private val cardSource: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/RecentsCallCardSheet.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/RecentsCallCardSheet.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String, src: String): String {
        val from = src.indexOf(start)
        assertTrue("missing section start: $start", from >= 0)
        val to = src.indexOf(end, from)
        assertTrue("missing section end: $end after $start", to > from)
        return src.substring(from, to)
    }

    private fun countIn(haystack: String, needle: String): Int = haystack.split(needle).size - 1

    // The exact fallback expression as it appears in source:
    private val fallback = ".ifBlank { stringResource(R.string.history_unknown) }"

    // --- Test 1: RecentsTab row title falls back to history_unknown ---
    @Test
    fun recentsTabRowTitleFallsBackToUnknownWhenCallerIsBlank() {
        // Section from the rowTitle val definition through the .ifBlank continuation
        val section = section(
            "val rowTitle = rec.remoteName.ifBlank",
            "val bucket = recentsTimeBucket",
            source
        )
        // The fallback .ifBlank { stringResource(R.string.history_unknown) } must be present
        // in the section bounded by the rowTitle val and the next val/def.
        assertTrue(
            "RecentsTab rowTitle section must contain the .ifBlank { stringResource(R.string.history_unknown) } continuation",
            section.contains(fallback)
        )
        // Source-wide: exactly one RecentsTab rowTitle site uses the full fallback expression.
        assertEquals(
            "exactly one RecentsTab rowTitle site uses the fallback",
            1, countIn(source, fallback)
        )
    }

    // --- Test 2: RecentsCallCardSheet card name falls back to history_unknown ---
    @Test
    fun recentsCallCardSheetNameFallsBackToUnknownWhenCallerIsBlank() {
        // Section from the card name Text through the .ifBlank continuation
        val section = section(
            "text = record.remoteName.ifBlank",
            "HorizontalDivider()",
            cardSource
        )
        // The fallback .ifBlank { stringResource(R.string.history_unknown) } must be present
        // in the section bounded by the Text assignment and the HorizontalDivider.
        assertTrue(
            "RecentsCallCardSheet card name section must contain the .ifBlank { stringResource(R.string.history_unknown) } continuation",
            section.contains(fallback)
        )
        // Source-wide: exactly one RecentsCallCardSheet card name site uses the full fallback expression.
        assertEquals(
            "exactly one RecentsCallCardSheet card name site uses the fallback",
            1, countIn(cardSource, fallback)
        )
    }
}