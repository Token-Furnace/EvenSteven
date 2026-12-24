package org.evensteven.phone.ui.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1151: the pure room/overLimit arithmetic of [VideoSendGate] must match the
 * send path's own carrier cap arithmetic (MmsLive: cap clamped
 * 50,000..1,000,000 default 300,000, minus 20,000 header reserve and the
 * text bytes). Android-bound paths (carrier config, content resolver) are
 * not exercised here.
 */
class VideoSendGateTest {

    @Test
    fun roomIsCapMinusHeaderReserveMinusText() {
        assertEquals(280_000, VideoSendGate.room(300_000, 0))
        assertEquals(279_500, VideoSendGate.room(300_000, 500))
        assertEquals(-1, VideoSendGate.room(50_000, 30_001))
    }

    @Test
    fun videoOverRoomCannotBeSent() {
        assertTrue(VideoSendGate.overLimit("video/mp4", 280_001, 300_000, 0))
        assertFalse(VideoSendGate.overLimit("video/mp4", 280_000, 300_000, 0))
        assertFalse(VideoSendGate.overLimit("video/mp4", 1, 300_000, 0))
    }

    @Test
    fun nonVideoNeverOverLimit() {
        assertFalse(VideoSendGate.overLimit("image/jpeg", 9_999_999, 300_000, 0))
        assertFalse(VideoSendGate.overLimit("image/gif", 9_999_999, 300_000, 0))
        assertFalse(VideoSendGate.overLimit(null, 9_999_999, 300_000, 0))
        assertFalse(VideoSendGate.overLimit("", 9_999_999, 300_000, 0))
        assertFalse(VideoSendGate.overLimit("application/pdf", 9_999_999, 300_000, 0))
    }

    @Test
    fun longTextShrinksTheRoom() {
        assertFalse(VideoSendGate.overLimit("video/mp4", 280_000, 300_000, 0))
        assertTrue(VideoSendGate.overLimit("video/mp4", 280_000, 300_000, 1))
        assertTrue(VideoSendGate.overLimit("video/mp4", 100_000, 300_000, 180_001))
    }
}
