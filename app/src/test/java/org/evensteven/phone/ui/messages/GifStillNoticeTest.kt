package org.evensteven.phone.ui.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1150: the pure room/stillOnly arithmetic of [GifStillNotice] must match
 * the send path's own carrier cap arithmetic (MmsLive: cap clamped
 * 50,000..1,000,000 default 300,000, minus 20,000 header reserve and the
 * text bytes). Android-bound paths (carrier config, content resolver) are
 * not exercised here.
 */
class GifStillNoticeTest {

    @Test
    fun roomIsCapMinusHeaderReserveMinusText() {
        assertEquals(280_000, GifStillNotice.room(300_000, 0))
        assertEquals(279_500, GifStillNotice.room(300_000, 500))
        assertEquals(-1, GifStillNotice.room(50_000, 30_001))
    }

    @Test
    fun gifOverRoomNeedsStillOnly() {
        assertTrue(GifStillNotice.stillOnly("image/gif", 280_001, 300_000, 0))
        assertFalse(GifStillNotice.stillOnly("image/gif", 280_000, 300_000, 0))
        assertFalse(GifStillNotice.stillOnly("image/gif", 1, 300_000, 0))
    }

    @Test
    fun nonGifNeverNeedsStillOnly() {
        assertFalse(GifStillNotice.stillOnly("image/jpeg", 9_999_999, 300_000, 0))
        assertFalse(GifStillNotice.stillOnly("image/png", 9_999_999, 300_000, 0))
        assertFalse(GifStillNotice.stillOnly(null, 9_999_999, 300_000, 0))
        assertFalse(GifStillNotice.stillOnly("", 9_999_999, 300_000, 0))
    }

    @Test
    fun longTextShrinksTheRoom() {
        // Fits with no text, does not fit once the text is accounted for.
        assertFalse(GifStillNotice.stillOnly("image/gif", 280_000, 300_000, 0))
        assertTrue(GifStillNotice.stillOnly("image/gif", 280_000, 300_000, 1))
        assertTrue(GifStillNotice.stillOnly("image/gif", 100_000, 300_000, 180_001))
    }
}
