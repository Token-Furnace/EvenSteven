package org.evensteven.phone.ui.settings

import org.evensteven.phone.service.npucaption.NpuModelProvisioner.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the #834 download/readiness phase text selection.
 *
 * Pure JVM (no Compose/Android): exercises the extracted seam used by
 * NpuCaptionDownloadStatus so the readying placeholder is shown only during
 * verify/unpack, never during the byte download.
 */
class NpuCaptionDownloadStatusTest {

    private val ready = "Getting the speech model ready..."
    private fun progressText(state: State.Running): String {
        val fraction = state.doneBytes.toFloat() / state.totalBytes.coerceAtLeast(1L)
        return "Downloading speech model: ${(fraction * 100).toInt()}% of ${state.totalBytes / 1_000_000L} MB"
    }

    @Test
    fun downloading_showsProgressText_notReadyingPlaceholder() {
        val state = State.Running(packId = "en-06b", doneBytes = 50L, totalBytes = 200_000_000L)

        val text = npuDownloadStatusText(state, ready, progressText(state))

        assertFalse(isReadyingPhase(state))
        assertEquals("Downloading speech model: 0% of 200 MB", text)
    }

    @Test
    fun readying_showsPlaceholder_notProgressText() {
        // Download bytes are complete; verify/unpack is in flight.
        val state = State.Running(
            packId = "en-06b",
            doneBytes = 200_000_000L,
            totalBytes = 200_000_000L,
            readying = true,
        )

        val text = npuDownloadStatusText(state, ready, progressText(state))

        assertTrue(isReadyingPhase(state))
        assertEquals(ready, text)
        assertFalse(text.contains("Downloading speech model"))
    }

    @Test
    fun phaseTransition_downloadThenReadyingThenTerminal() {
        val downloading = State.Running("en-06b", 199_000_000L, 200_000_000L)
        val readying = State.Running("en-06b", 200_000_000L, 200_000_000L, readying = true)

        val downloadingText = npuDownloadStatusText(downloading, ready, progressText(downloading))
        val readyingText = npuDownloadStatusText(readying, ready, progressText(readying))

        assertTrue(downloadingText.contains("Downloading speech model"))
        assertFalse(downloadingText.contains(ready))
        assertEquals(ready, readyingText)
        assertFalse(readyingText.contains("Downloading speech model"))

        // Terminal states leave Running, so the status row renders nothing.
        val ready: State = State.Ready("en-06b")
        val failed: State = State.Failed("en-06b", org.evensteven.phone.service.npucaption.NpuModelDownloader.Reason.CORRUPT)
        assertFalse(ready is State.Running)
        assertFalse(failed is State.Running)
    }
}
