package org.evensteven.phone.sip

import org.evensteven.phone.model.SipCallStatsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #754 Defect A: media-inactivity policy at the pure seam.
 *
 * The tracker is engine-neutral: engines only feed it per-sample RX evidence
 * ("did any RTP or RTCP arrive since the last sample"), never a rate or a
 * packet size. It must therefore stay ALIVE on sparse-but-alive media
 * (#557: ARC off, fixed 20 ms ptime - sparse is legitimate), must not decide
 * anything while media is not expected (hold), and must never claim ALIVE
 * when the engine gives no evidence at all (baresip without call stats).
 */
class MediaActivityTrackerTest {

    private fun tracker(
        windowMs: Long = 12_000L,
        graceMs: Long = 5_000L,
    ) = MediaActivityTracker(inactivityWindowMs = windowMs, startGraceMs = graceMs)

    private fun sample(
        packets: Long = 0L,
        bytes: Long = 0L,
        rtcp: Boolean = false,
    ) = MediaActivitySample(rxPackets = packets, rxBytes = bytes, rtcpActive = rtcp)

    @Test
    fun beforeStartNothingIsDecided() {
        val t = tracker()
        assertEquals(MediaActivityVerdict.NOT_MONITORING, t.onSample(0L, sample(packets = 10)))
    }

    @Test
    fun noEvidenceIsUnsupportedNeverAlive() {
        val t = tracker()
        t.start(0L)
        // An engine without call stats (baresip today) returns null forever.
        // The verdict must stay UNSUPPORTED at any time - never ALIVE.
        assertEquals(MediaActivityVerdict.UNSUPPORTED, t.onSample(1_000L, null))
        assertEquals(MediaActivityVerdict.UNSUPPORTED, t.onSample(60_000L, null))
    }

    @Test
    fun advancingPacketsKeepItAlive() {
        val t = tracker()
        t.start(0L)
        var packets = 100L
        var now = 0L
        repeat(60) {
            now += 1_000L
            packets += 50L
            assertEquals(MediaActivityVerdict.ALIVE, t.onSample(now, sample(packets = packets)))
        }
    }

    @Test
    fun frozenCountersStarveExactlyAtTheWindow() {
        val t = tracker()
        t.start(0L)
        assertEquals(MediaActivityVerdict.ALIVE, t.onSample(0L, sample(packets = 500)))
        var now = 0L
        repeat(11) {
            now += 1_000L
            assertEquals("t=$now", MediaActivityVerdict.ALIVE, t.onSample(now, sample(packets = 500)))
        }
        assertEquals(MediaActivityVerdict.STARVED, t.onSample(12_000L, sample(packets = 500)))
    }

    @Test
    fun startGraceDelaysStarvationWhenRxNeverStarts() {
        val t = tracker(windowMs = 12_000L, graceMs = 5_000L)
        t.start(0L)
        // No RX at all from the first sample: the grace period must expire
        // before the inactivity window starts counting.
        var now = 0L
        repeat(16) {
            now += 1_000L
            assertEquals("t=$now", MediaActivityVerdict.ALIVE, t.onSample(now, sample()))
        }
        // grace (5 s) + window (12 s) = first STARVED at t = 17 s.
        assertEquals(MediaActivityVerdict.STARVED, t.onSample(17_000L, sample()))
    }

    @Test
    fun holdSuspendsMonitoringAndResumeGetsAFreshClock() {
        val t = tracker()
        t.start(0L)
        t.onSample(0L, sample(packets = 10))
        t.pause()
        // Held calls legitimately carry no media: no verdict while paused,
        // however long the hold lasts.
        assertEquals(MediaActivityVerdict.NOT_MONITORING, t.onSample(60_000L, sample(packets = 10)))
        t.resume(60_000L)
        assertEquals(MediaActivityVerdict.ALIVE, t.onSample(61_000L, sample(packets = 10)))
        assertEquals(MediaActivityVerdict.ALIVE, t.onSample(72_000L, sample(packets = 10)))
        assertEquals(MediaActivityVerdict.STARVED, t.onSample(73_000L, sample(packets = 10)))
    }

    @Test
    fun rtcpAloneKeepsItAlive() {
        val t = tracker()
        t.start(0L)
        t.onSample(0L, sample(packets = 7, rtcp = true))
        // RTP frozen but RTCP still arriving (far-end hold or a talker that
        // sends receiver reports only): must not starve.
        var now = 0L
        repeat(30) {
            now += 1_000L
            assertEquals(MediaActivityVerdict.ALIVE, t.onSample(now, sample(packets = 7, rtcp = true)))
        }
    }

    @Test
    fun byteGrowthAloneCountsAsActivity() {
        val t = tracker()
        t.start(0L)
        t.onSample(0L, sample(packets = 7, bytes = 100))
        assertEquals(MediaActivityVerdict.ALIVE, t.onSample(13_000L, sample(packets = 7, bytes = 260)))
    }

    @Test
    fun firstSampleWithExistingRxCountsAsActivity() {
        val t = tracker()
        t.start(0L)
        // A tracker started mid-call (e.g. after resume) must not treat the
        // already-counted RX as absence.
        assertEquals(MediaActivityVerdict.ALIVE, t.onSample(1_000L, sample(packets = 900)))
        assertEquals(MediaActivityVerdict.ALIVE, t.onSample(12_000L, sample(packets = 900)))
        assertEquals(MediaActivityVerdict.STARVED, t.onSample(13_000L, sample(packets = 900)))
    }

    @Test
    fun counterResetRebasesInsteadOfStarving() {
        val t = tracker()
        t.start(0L)
        t.onSample(0L, sample(packets = 900))
        // A media restart renumbers the counters downward. That is a fresh
        // stream, not a dead one: rebase and count it as activity.
        assertEquals(MediaActivityVerdict.ALIVE, t.onSample(13_000L, sample(packets = 2)))
        assertEquals(MediaActivityVerdict.ALIVE, t.onSample(24_000L, sample(packets = 2)))
        assertEquals(MediaActivityVerdict.STARVED, t.onSample(25_000L, sample(packets = 2)))
    }

    @Test
    fun sparseButAliveMediaNeverStarves() {
        val t = tracker()
        t.start(0L)
        var packets = 0L
        var now = 0L
        // One received packet every 11 s: far sparser than any real codec,
        // still alive. Any rate/size threshold would fail this; absence
        // detection must not.
        repeat(20) {
            now += 11_000L
            packets += 1L
            assertEquals("t=$now", MediaActivityVerdict.ALIVE, t.onSample(now, sample(packets = packets, bytes = packets * 33)))
        }
    }

    @Test
    fun activityAfterStarvationRecovers() {
        val t = tracker()
        t.start(0L)
        t.onSample(0L, sample(packets = 5))
        assertEquals(MediaActivityVerdict.STARVED, t.onSample(13_000L, sample(packets = 5)))
        assertEquals(MediaActivityVerdict.ALIVE, t.onSample(14_000L, sample(packets = 6)))
    }

    @Test
    fun stopEndsMonitoring() {
        val t = tracker()
        t.start(0L)
        t.stop()
        assertEquals(MediaActivityVerdict.NOT_MONITORING, t.onSample(1_000L, sample(packets = 1)))
    }

    private fun snapshot(packets: Int, bytes: Int, rtcpKbps: Float = 0f) = SipCallStatsSnapshot(
        remotePeer = "", sipCallId = "", audioCodec = "PCMU", audioSampleRateHz = 8_000,
        videoCodec = "", encryption = "None", downloadKbps = 0f, uploadKbps = 0f,
        packetsRecv = packets, packetsSent = 0, bytesRecv = bytes, bytesSent = 0,
        lossRateRxPercent = 0f, lossRateTxPercent = 0f, discardedPackets = 0,
        jitterMs = 0f, roundTripMs = 0f, rtcpDownloadKbps = rtcpKbps,
    )

    @Test
    fun snapshotMapsCountersAndRtcpBandwidthToEvidence() {
        assertEquals(
            MediaActivitySample(rxPackets = 5L, rxBytes = 100L, rtcpActive = false),
            snapshot(packets = 5, bytes = 100).toMediaActivitySample(),
        )
        assertEquals(
            MediaActivitySample(rxPackets = 5L, rxBytes = 100L, rtcpActive = true),
            snapshot(packets = 5, bytes = 100, rtcpKbps = 2.5f).toMediaActivitySample(),
        )
    }
}
