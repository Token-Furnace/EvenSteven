package org.evensteven.phone.sip.baresip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #819: the RTCP freshness tracker exposes the report age next to its recent bit. */
class RtcpFreshnessTrackerTest {
    private var nowMs = 0L
    private val tracker = RtcpFreshnessTracker(nowMs = { nowMs })

    private fun stats(rtcpSent: Long = 0L) = NativeCallStats(
        audioRxPackets = 120, audioRxBytes = 19_200,
        audioTxPackets = 130, audioTxBytes = 20_800,
        audioRxBitrate = 64_000, audioTxBitrate = 66_000,
        audioRxErrors = 0, audioTxErrors = 0,
        videoRxPackets = 0, videoRxBytes = 0, videoTxPackets = 0, videoTxBytes = 0,
        videoRxBitrate = 0, videoTxBitrate = 0, videoRxErrors = 0, videoTxErrors = 0,
        rtcpRxSent = rtcpSent, rtcpRxLost = 6, rtcpRxJitterUs = 4_500,
        rtcpRttUs = 23_000, rtcpTxSent = 400, rtcpTxLost = 2, rtcpTxJitterUs = 1_000,
        audioSampleRateHz = 16_000,
    )

    @Test
    fun firstReadProvesNothingSoAgeIsUnknownAndNotRecent() {
        assertFalse(tracker.observe("c1", stats(rtcpSent = 10)))
        assertNull(tracker.ageMs("c1", stats(rtcpSent = 10)))
        assertFalse(tracker.observe("c1", stats(rtcpSent = 10)))
    }

    @Test
    fun changedReportAgesZeroThenGrows() {
        assertNull(tracker.ageMs("c1", stats(rtcpSent = 10)))
        nowMs += 1_000
        assertEquals(0L, tracker.ageMs("c1", stats(rtcpSent = 20)))
        nowMs += 5_000
        assertEquals(5_000L, tracker.ageMs("c1", stats(rtcpSent = 20)))
    }

    @Test
    fun ageSharesStateWithTheRecentBit() {
        assertNull(tracker.ageMs("c1", stats(rtcpSent = 10)))
        nowMs += 1_000
        val fresh = stats(rtcpSent = 20)
        assertEquals(0L, tracker.ageMs("c1", fresh))
        assertTrue("fresh age keeps the recent bit true", tracker.observe("c1", fresh))
    }

    @Test
    fun rttOnlyChangeDoesNotStamp() {
        assertNull(tracker.ageMs("c1", stats(rtcpSent = 10)))
        nowMs += 1_000
        // RTT is SR-derived: a report that only moved RTT proves no block.
        assertNull(tracker.ageMs("c1", stats(rtcpSent = 10).copy(rtcpRttUs = 99_000)))
        assertFalse(tracker.observe("c1", stats(rtcpSent = 10).copy(rtcpRttUs = 99_000)))
        nowMs += 500
        assertEquals(0L, tracker.ageMs("c1", stats(rtcpSent = 20)))
        assertTrue(tracker.observe("c1", stats(rtcpSent = 20)))
    }

    @Test
    fun recentBitExpiresWithTheWindowWhileAgeKeepsGrowing() {
        assertNull(tracker.ageMs("c1", stats(rtcpSent = 10)))
        nowMs += 1_000
        assertEquals(0L, tracker.ageMs("c1", stats(rtcpSent = 20)))
        nowMs += RtcpFreshnessTracker.DEFAULT_FRESH_WINDOW_MS + 1
        val same = stats(rtcpSent = 20)
        assertEquals(RtcpFreshnessTracker.DEFAULT_FRESH_WINDOW_MS + 1, tracker.ageMs("c1", same))
        assertFalse(tracker.observe("c1", same))
        nowMs += 1_000
        assertEquals(0L, tracker.ageMs("c1", stats(rtcpSent = 30)))
        assertTrue(tracker.observe("c1", stats(rtcpSent = 30)))
    }
}
