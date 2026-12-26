package org.evensteven.phone.ui.incall

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1360: captions can be turned off from the controls; default is on.
 * Seam: [shouldShowVideoCaptions] gates the VideoSubtitles rendering.
 */
class InCallCaptionsToggleTest {

    @Test
    fun captionsShowByDefaultWhenVisible() {
        assertTrue("default-on captions show when reducer says visible",
            shouldShowVideoCaptions(captionsEnabled = true, captionsVisible = true))
    }

    @Test
    fun captionsHiddenWhenTurnedOff() {
        assertFalse("toggled-off captions never render, even when visible",
            shouldShowVideoCaptions(captionsEnabled = false, captionsVisible = true))
    }

    @Test
    fun captionsHiddenWhenReducerSaysNotVisible() {
        assertFalse("nothing renders while captions are not visible (locked/empty)",
            shouldShowVideoCaptions(captionsEnabled = true, captionsVisible = false))
        assertFalse("off and not visible stays hidden",
            shouldShowVideoCaptions(captionsEnabled = false, captionsVisible = false))
    }
}
