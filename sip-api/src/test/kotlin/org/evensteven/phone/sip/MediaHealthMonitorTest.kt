package org.evensteven.phone.sip

import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.VideoStreamStats
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #754 Defect A: media connection-health policy at the pure seam.
 *
 * The monitor is engine-neutral: engines only feed it per-sample RX evidence
 * ("did any RTP or RTCP arrive since the last sample"), never a rate or a
 * packet size. It must stay ESTABLISHED on sparse-but-alive media (#557: ARC
 * off, fixed 20 ms ptime - sparse is legitimate), must not decide anything
 * while media is not expected (hold), must separate an interruption from a
 * confirmed loss (red-team §7.2), and must never claim ESTABLISHED when the
 * engine gives no evidence at all (baresip without call stats).
 */
class MediaHealthMonitorTest {

    private fun monitor(
        interruptMs: Long = 12_000L,
        confirmMs: Long = 18_000L,
        graceMs: Long = 5_000L,
    ) = MediaHealthMonitor(
        interruptAfterMs = interruptMs,
        confirmLossAfterMs = confirmMs,
        startGraceMs = graceMs,
    )

    private fun sample(
        packets: Long = 0L,
        bytes: Long = 0L,
        rtcp: Boolean = false,
        videoPackets: Long? = null,
    ) = MediaActivitySample(
        rxPackets = packets,
        rxBytes = bytes,
        rtcpActive = rtcp,
        videoRxPackets = videoPackets,
    )

    @Test
    fun beforeStartNothingIsDecided() {
        val m = monitor()
        assertEquals(MediaHealthState.NOT_MONITORING, m.onSample(0L, sample(packets = 10)))
    }

    @Test
    fun noEvidenceIsUnsupportedNeverEstablished() {
        val m = monitor()
        m.start(0L)
        // An engine without call stats (baresip today) returns null forever.
        // The state must stay UNSUPPORTED at any time - never ESTABLISHED.
        assertEquals(MediaHealthState.UNSUPPORTED, m.onSample(1_000L, null))
        assertEquals(MediaHealthState.UNSUPPORTED, m.onSample(60_000L, null))
    }

    @Test
    fun advancingPacketsStayEstablished() {
        val m = monitor()
        m.start(0L)
        var packets = 100L
        var now = 0L
        repeat(60) {
            now += 1_000L
            packets += 50L
            assertEquals(MediaHealthState.ESTABLISHED, m.onSample(now, sample(packets = packets)))
        }
    }

    @Test
    fun interruptionComesBeforeConfirmedLoss() {
        val m = monitor()
        m.start(0L)
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(0L, sample(packets = 500)))
        var now = 0L
        repeat(11) {
            now += 1_000L
            assertEquals("t=$now", MediaHealthState.ESTABLISHED, m.onSample(now, sample(packets = 500)))
        }
        // 12 s: interrupted (logged, no hangup decision).
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(12_000L, sample(packets = 500)))
        // 13..17 s: still only an interruption - a brief transition can recover.
        for (t in 13_000L..17_000L step 1_000L) {
            assertEquals("t=$t", MediaHealthState.MEDIA_INTERRUPTED, m.onSample(t, sample(packets = 500)))
        }
        // 18 s: confirmed loss, only now may the call end.
        assertEquals(
            MediaHealthState.CONFIRMED_CONNECTION_LOSS,
            m.onSample(18_000L, sample(packets = 500)),
        )
    }

    @Test
    fun briefTransitionThenRecoveryNeverConfirms() {
        val m = monitor()
        m.start(0L)
        m.onSample(0L, sample(packets = 10))
        for (t in 1_000L..11_000L step 1_000L) m.onSample(t, sample(packets = 10))
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(12_000L, sample(packets = 10)))
        // Network comes back: one packet, then steady media.
        assertEquals(MediaHealthState.RECOVERY_IN_PROGRESS, m.onSample(13_000L, sample(packets = 11)))
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(14_000L, sample(packets = 30)))
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(15_000L, sample(packets = 60)))
    }

    @Test
    fun aStrayPacketRestartsTheLossClockFromThatPacket() {
        val m = monitor()
        m.start(0L)
        m.onSample(0L, sample(packets = 10))
        m.onSample(12_000L, sample(packets = 10))
        assertEquals(MediaHealthState.RECOVERY_IN_PROGRESS, m.onSample(13_000L, sample(packets = 11)))
        // No further packets: the clock runs from the stray packet at 13 s.
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(14_000L, sample(packets = 11)))
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(25_000L, sample(packets = 11)))
        assertEquals(
            MediaHealthState.CONFIRMED_CONNECTION_LOSS,
            m.onSample(31_000L, sample(packets = 11)),
        )
    }

    @Test
    fun startGraceDelaysInterruptionWhenRxNeverStarts() {
        val m = monitor()
        m.start(0L)
        var now = 0L
        repeat(16) {
            now += 1_000L
            assertEquals("t=$now", MediaHealthState.ESTABLISHED, m.onSample(now, sample()))
        }
        // grace (5 s) + interruption window (12 s) = 17 s.
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(17_000L, sample()))
        // grace + confirmation window = 23 s.
        assertEquals(
            MediaHealthState.CONFIRMED_CONNECTION_LOSS,
            m.onSample(23_000L, sample()),
        )
    }

    @Test
    fun holdIsIntentionallyInactiveAndResumeGetsFreshWindows() {
        val m = monitor()
        m.start(0L)
        m.onSample(0L, sample(packets = 10))
        m.pause()
        // Held calls legitimately carry no media: no verdict while paused,
        // however long the hold lasts.
        assertEquals(MediaHealthState.INTENTIONALLY_INACTIVE, m.onSample(60_000L, sample(packets = 10)))
        m.resume(60_000L)
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(61_000L, sample(packets = 10)))
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(72_000L, sample(packets = 10)))
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(73_000L, sample(packets = 10)))
    }

    @Test
    fun rtcpAloneInterruptsThenConfirmsAtRtpBound() {
        // #754 F5 (replaces the 30 s first cut): RTCP alone must not keep an
        // answered call alive forever, but a living silent far side (DTX,
        // IVR wait, voicemail recording) is indistinguishable from a dead
        // peer behind a PBX at this endpoint. The finite backstop is 180 s:
        // warning (MEDIA_INTERRUPTED) at 12 s, no cut at the 30-60 s silent
        // shapes, confirmed loss only at the bound.
        val m = monitor()
        m.start(0L)
        m.onSample(0L, sample(packets = 7, rtcp = true))
        var now = 0L
        repeat(11) {
            now += 1_000L
            assertEquals(MediaHealthState.ESTABLISHED, m.onSample(now, sample(packets = 7, rtcp = true)))
        }
        repeat(168) {
            now += 1_000L
            assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(now, sample(packets = 7, rtcp = true)))
        }
        now += 1_000L
        assertEquals(180_000L, now)
        assertEquals(MediaHealthState.CONFIRMED_CONNECTION_LOSS, m.onSample(now, sample(packets = 7, rtcp = true)))
    }

    @Test
    fun videoRtpAloneKeepsCallEstablishedUntilVideoStops() {
        // #754 F6: the primary counter is audio-only on Linphone. Audio RTP
        // frozen while video packets advance must stay ESTABLISHED; once
        // video also stops (RTCP still arriving), the same finite RTP bound
        // confirms from the last video packet.
        val m = monitor()
        m.start(0L)
        m.onSample(0L, sample(packets = 7, rtcp = true, videoPackets = 100L))
        var now = 0L
        repeat(60) {
            now += 1_000L
            assertEquals(
                MediaHealthState.ESTABLISHED,
                m.onSample(now, sample(packets = 7, rtcp = true, videoPackets = 100L + now / 1_000L)),
            )
        }
        // Video frozen at 160 from t=60s; RTCP continues. Interrupted at the
        // 12 s RTP-absence mark (t=72s), confirmed at last-video + 180 s
        // (t=240s): the bound is an absence duration, not an absolute time.
        repeat(179) {
            now += 1_000L
            val expected = if (now < 72_000L) MediaHealthState.ESTABLISHED else MediaHealthState.MEDIA_INTERRUPTED
            assertEquals("t=$now", expected, m.onSample(now, sample(packets = 7, rtcp = true, videoPackets = 160L)))
        }
        now += 1_000L
        assertEquals(240_000L, now)
        assertEquals(
            MediaHealthState.CONFIRMED_CONNECTION_LOSS,
            m.onSample(now, sample(packets = 7, rtcp = true, videoPackets = 160L)),
        )
    }

    @Test
    fun interruptedRtpOnlyDistinguishesRtcpAliveFromTotalAbsence() {
        // #754 wording split cause flag: RTCP alive + RTP absent at the 12 s
        // mark is RTP-only; no packets at all is not.
        val rtcpAlive = monitor()
        rtcpAlive.start(0L)
        rtcpAlive.onSample(0L, sample(packets = 7, rtcp = true))
        repeat(12) { rtcpAlive.onSample((it + 1) * 1_000L, sample(packets = 7, rtcp = true)) }
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, rtcpAlive.state())
        assertEquals(true, rtcpAlive.interruptedRtpOnly())

        val total = monitor()
        total.start(0L)
        total.onSample(0L, sample(packets = 7))
        repeat(12) { total.onSample((it + 1) * 1_000L, sample(packets = 7)) }
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, total.state())
        assertEquals(false, total.interruptedRtpOnly())

        // RTP returns: the cause flag clears with the interruption.
        total.onSample(13_000L, sample(packets = 8))
        assertEquals(false, total.interruptedRtpOnly())
    }

    @Test
    fun rtpResumesAfterRtcpOnlyInterruption() {
        val m = monitor()
        m.start(0L)
        m.onSample(0L, sample(packets = 7, rtcp = true))
        repeat(12) { now -> m.onSample((now + 1) * 1_000L, sample(packets = 7, rtcp = true)) }
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(13_000L, sample(packets = 7, rtcp = true)))
        assertEquals(MediaHealthState.RECOVERY_IN_PROGRESS, m.onSample(14_000L, sample(packets = 8, rtcp = true)))
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(15_000L, sample(packets = 9, rtcp = true)))
    }

    @Test
    fun byteGrowthAloneCountsAsActivity() {
        val m = monitor()
        m.start(0L)
        m.onSample(0L, sample(packets = 7, bytes = 100))
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(13_000L, sample(packets = 7, bytes = 260)))
    }

    @Test
    fun firstSampleWithExistingRxCountsAsActivity() {
        val m = monitor()
        m.start(0L)
        // A monitor started mid-call (after resume) must not treat the
        // already-counted RX as absence.
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(1_000L, sample(packets = 900)))
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(12_000L, sample(packets = 900)))
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(13_000L, sample(packets = 900)))
    }

    @Test
    fun counterResetRebasesInsteadOfConfirmingLoss() {
        val m = monitor()
        m.start(0L)
        m.onSample(0L, sample(packets = 900))
        // A media restart renumbers the counters downward. That is a fresh
        // stream, not a dead one: rebase and count it as activity.
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(13_000L, sample(packets = 2)))
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(24_000L, sample(packets = 2)))
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(25_000L, sample(packets = 2)))
    }

    @Test
    fun sparseButAliveMediaNeverConfirmsLoss() {
        val m = monitor()
        m.start(0L)
        var packets = 0L
        var now = 0L
        // One received packet every 11 s: far sparser than any real codec,
        // still alive. Any rate/size threshold would fail this; absence
        // detection must not.
        repeat(20) {
            now += 11_000L
            packets += 1L
            val state = m.onSample(now, sample(packets = packets, bytes = packets * 33))
            assertEquals("t=$now", MediaHealthState.ESTABLISHED, state)
        }
    }

    @Test
    fun stopEndsMonitoring() {
        val m = monitor()
        m.start(0L)
        m.stop()
        assertEquals(MediaHealthState.NOT_MONITORING, m.onSample(1_000L, sample(packets = 1)))
    }

    @Test
    fun nullSampleKeepsProgressAndUpdatesState() {
        val m = monitor()
        m.start(0L)
        m.onSample(0L, sample(packets = 10))
        // A null sample is reported honestly by onSample AND reflected by
        // state(), but it neither erases the loss clock nor grants extra time.
        assertEquals(MediaHealthState.UNSUPPORTED, m.onSample(5_000L, null))
        assertEquals(MediaHealthState.UNSUPPORTED, m.state())
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(13_000L, sample(packets = 10)))
    }

    @Test
    fun aStillSendingPeerIsNotAFarEndDeath() {
        val m = monitor()
        m.start(0L)
        m.onSample(0L, sample(packets = 10))
        m.onSample(12_000L, sample(packets = 10))
        // One packet after the interruption pushes the confirmation clock to
        // that packet (documented trade-off: sparse-but-alive must never be
        // killed, #557). A peer that sends NOTHING confirms at 18 s instead.
        assertEquals(MediaHealthState.RECOVERY_IN_PROGRESS, m.onSample(13_000L, sample(packets = 11)))
        assertEquals(
            MediaHealthState.CONFIRMED_CONNECTION_LOSS,
            m.onSample(31_000L, sample(packets = 11)),
        )
    }

    @Test
    fun rtcpFromTheFarSideCountsAsLiveness() {
        val m = monitor()
        m.start(0L)
        // Peer that never sent RTP (sendonly announcement): the RTP-absence
        // clock never arms, so RTCP alone keeps the call established even
        // past the RTP-only bound (#754 guard, pinned past 180 s).
        var now = 0L
        repeat(190) {
            now += 1_000L
            assertEquals(MediaHealthState.ESTABLISHED, m.onSample(now, sample(rtcp = true)))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun confirmationWindowMustBeLongerThanInterruptionWindow() {
        MediaHealthMonitor(interruptAfterMs = 18_000L, confirmLossAfterMs = 12_000L)
    }

    private fun snapshot(
        packets: Int,
        bytes: Int,
        rtcpKbps: Float = 0f,
        rtcpRecent: Boolean = false,
        videoPackets: Long? = null,
    ) = SipCallStatsSnapshot(
        remotePeer = "", sipCallId = "", audioCodec = "PCMU", audioSampleRateHz = 8_000,
        videoCodec = "", encryption = "None", downloadKbps = 0f, uploadKbps = 0f,
        packetsRecv = packets, packetsSent = 0, bytesRecv = bytes, bytesSent = 0,
        lossRateRxPercent = 0f, lossRateTxPercent = 0f, discardedPackets = 0,
        jitterMs = 0f, roundTripMs = 0f, rtcpDownloadKbps = rtcpKbps,
        rtcpRecent = rtcpRecent,
        videoStream = videoPackets?.let {
            VideoStreamStats(
                packetsReceived = it,
                packetsSent = 0L,
                downloadKbps = 0f,
                uploadKbps = 0f,
                lossRxPercent = 0f,
                lossTxPercent = 0f,
                jitterMs = 0f,
            )
        },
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

    @Test
    fun snapshotMapsVideoPacketsSeparatelyFromAudioCounters() {
        // #754 F6: Linphone reports video packets in videoStream, not in the
        // audio packetsRecv counter; both must reach the monitor.
        assertEquals(
            MediaActivitySample(rxPackets = 5L, rxBytes = 100L, rtcpActive = false, videoRxPackets = 123L),
            snapshot(packets = 5, bytes = 100, videoPackets = 123L).toMediaActivitySample(),
        )
        assertEquals(
            MediaActivitySample(rxPackets = 5L, rxBytes = 100L, rtcpActive = false, videoRxPackets = null),
            snapshot(packets = 5, bytes = 100).toMediaActivitySample(),
        )
    }

    @Test
    fun snapshotRtcpReportFreshnessCountsAsEvidenceWithoutABandwidth() {
        // Baresip path: no RTCP RX bandwidth exists, only proof that a new
        // RTCP report was observed. It must count exactly like the
        // Linphone sliding-window bandwidth and never be faked into it.
        assertEquals(
            MediaActivitySample(rxPackets = 5L, rxBytes = 100L, rtcpActive = true),
            snapshot(packets = 5, bytes = 100, rtcpRecent = true).toMediaActivitySample(),
        )
    }

    @Test
    fun staleRtcpReportIsNotEvidence() {
        val m = monitor()
        m.start(0L)
        m.onSample(0L, sample(packets = 7))
        // Frozen RTP and no recent RTCP: the absence clock runs.
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(11_000L, sample(packets = 7)))
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(13_000L, sample(packets = 7)))
        assertEquals(MediaHealthState.CONFIRMED_CONNECTION_LOSS, m.onSample(31_000L, sample(packets = 7)))
    }
}
