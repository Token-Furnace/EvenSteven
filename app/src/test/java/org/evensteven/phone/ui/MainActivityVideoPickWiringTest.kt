package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1262 planner change (2): the video pick no longer silently downgrades
 * video to audio after a line is picked. The picker lists only capable lines
 * for a video call, and every pick path places exactly what was requested.
 */
class MainActivityVideoPickWiringTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt")
    ).first { it.exists() }.readText()

    @Test
    fun onSelectLine_placesRequestedVideoWithoutSilentDowngrade() {
        val onSelect = source.substringAfterLast("onSelectLine = { chosenLine ->")
            .substringBefore("onDismiss = {")
        assertTrue(
            "the pick must place with exactly the requested video flag",
            onSelect.contains("pick.withVideo")
        )
        assertTrue(
            "number, chosen line, display name and video flag all forwarded",
            onSelect.contains("pick.number,") &&
                onSelect.contains("chosenLine,") &&
                onSelect.contains("pick.displayName,")
        )
        assertFalse(
            "the silent video->audio downgrade after picking must be gone",
            source.contains("chosenLineCanOfferVideo")
        )
    }

    @Test
    fun askFlow_passesVideoFlagIntoPickerFilter() {
        val ask = source.substringAfter("pendingLinePick?.let { pick ->")
            .substringBefore("activeMessageThreadKey")
        assertTrue(
            "the video pick must open the picker with the video filter",
            ask.contains("withVideo = pick.withVideo")
        )
    }
}
