package org.evensteven.phone.sip

import org.evensteven.phone.model.SipCallStatsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831 G1: per-second uplink debug figure at the pure media-sampler seam.
 *
 * The monitor carries the existing RX evidence unchanged and adds the mic
 * flags and the cumulative RTP-sent delta from successive raw stats
 * snapshots. Every null means "the engine did not report it", never a
 * fabricated zero; a counter reset is a negative delta, never clamped.
 */
class MediaHealthMonitorDebugFigureTest {

    private fun snapshot(
        packetsRecv: Int = 10,
        bytesRecv: Int = 100,
        packetsSent: Int = 0,
        rtcpKbps: Float = 0f,
        rtcpRecent: Boolean = false,
        micEnabled: Boolean? = null,
        microphoneMuted: Boolean? = null,
    ) = SipCallStatsSnapshot(
        remotePeer = "", sipCallId = "", audioCodec = "PCMU", audioSampleRateHz = 8_000,
        videoCodec = "", encryption = "None", downloadKbps = 0f, uploadKbps = 0f,
        packetsRecv = packetsRecv, packetsSent = packetsSent,
        bytesRecv = bytesRecv, bytesSent = 0,
        lossRateRxPercent = 0f, lossRateTxPercent = 0f, discardedPackets = 0,
        jitterMs = 0f, roundTripMs = 0f,
        rtcpDownloadKbps = rtcpKbps, rtcpRecent = rtcpRecent,
        micEnabled = micEnabled, microphoneMuted = microphoneMuted,
    )

    private fun rx(snapshot: SipCallStatsSnapshot) = snapshot.toMediaActivitySample()

    @Test
    fun firstTickHasNoDeltaAndCarriesExistingSamplerFields() {
        val m = MediaHealthMonitor()
        assertNull(m.lastDebugFigure())
        m.start(0L)
        assertNull(m.lastDebugFigure())
        val snap = snapshot(
            packetsRecv = 12,
            bytesRecv = 345,
            packetsSent = 100,
            rtcpKbps = 2.5f,
            micEnabled = true,
            microphoneMuted = false,
        )
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(1_000L, rx(snap)))
        val figure = m.onDebugSnapshot(snap)
        assertEquals(figure, m.lastDebugFigure())
        assertEquals(MediaHealthState.ESTABLISHED, figure.state)
        assertEquals(12L, figure.rxPackets)
        assertEquals(345L, figure.rxBytes)
        assertEquals(true, figure.rtcpActive)
        assertNull(figure.rtpSentDelta)
        assertEquals(true, figure.micEnabled)
        assertEquals(false, figure.microphoneMuted)
    }

    @Test
    fun deltaIsTheDifferenceBetweenSuccessiveSentCounters() {
        val m = MediaHealthMonitor()
        m.start(0L)
        val first = snapshot(packetsSent = 100, micEnabled = true, microphoneMuted = false)
        m.onSample(1_000L, rx(first))
        assertNull(m.onDebugSnapshot(first).rtpSentDelta)

        val second = snapshot(packetsSent = 150, micEnabled = true, microphoneMuted = false)
        m.onSample(2_000L, rx(second))
        assertEquals(50L, m.onDebugSnapshot(second).rtpSentDelta)

        // No RTP sent during this interval is a reported zero, not "unknown".
        val third = snapshot(packetsSent = 150, micEnabled = true, microphoneMuted = false)
        m.onSample(3_000L, rx(third))
        assertEquals(0L, m.onDebugSnapshot(third).rtpSentDelta)

        val fourth = snapshot(packetsSent = 203, micEnabled = true, microphoneMuted = false)
        m.onSample(4_000L, rx(fourth))
        assertEquals(53L, m.onDebugSnapshot(fourth).rtpSentDelta)
    }

    @Test
    fun nullSnapshotYieldsNullFigureFieldsAndNoDelta() {
        val m = MediaHealthMonitor()
        m.start(0L)
        val first = snapshot(packetsSent = 100, micEnabled = true, microphoneMuted = false)
        m.onSample(1_000L, rx(first))
        m.onDebugSnapshot(first)

        assertEquals(MediaHealthState.UNSUPPORTED, m.onSample(2_000L, null))
        val figure = m.onDebugSnapshot(null)
        assertEquals(MediaHealthState.UNSUPPORTED, figure.state)
        assertNull(figure.rxPackets)
        assertNull(figure.rxBytes)
        assertNull(figure.rtcpActive)
        assertNull(figure.micEnabled)
        assertNull(figure.microphoneMuted)
        assertNull(figure.rtpSentDelta)

        // The sent baseline is kept across a null gap (like the RX baseline),
        // so the next real snapshot still reports the delta since the last one.
        val next = snapshot(packetsSent = 140, micEnabled = true, microphoneMuted = false)
        m.onSample(3_000L, rx(next))
        assertEquals(40L, m.onDebugSnapshot(next).rtpSentDelta)
    }

    @Test
    fun sentCounterResetIsANegativeDeltaNeverClampedToZero() {
        val m = MediaHealthMonitor()
        m.start(0L)
        val before = snapshot(packetsSent = 500)
        m.onSample(1_000L, rx(before))
        m.onDebugSnapshot(before)
        // Counter reset (new media stream): the honest difference is negative,
        // so a reset cannot masquerade as "zero RTP sent".
        val reset = snapshot(packetsSent = 10)
        m.onSample(2_000L, rx(reset))
        val delta = m.onDebugSnapshot(reset).rtpSentDelta
        assertEquals(-490L, delta)
        assertTrue(delta!! < 0L)
        // And it rebases from the new value on the following tick.
        val after = snapshot(packetsSent = 60)
        m.onSample(3_000L, rx(after))
        assertEquals(50L, m.onDebugSnapshot(after).rtpSentDelta)
    }

    @Test
    fun pauseResumeAndRestartStartAFreshBaseline() {
        val m = MediaHealthMonitor()
        m.start(0L)
        val first = snapshot(packetsSent = 100)
        m.onSample(1_000L, rx(first))
        assertNull(m.onDebugSnapshot(first).rtpSentDelta)

        m.pause()
        assertNull(m.lastDebugFigure())
        m.resume(2_000L)
        val resumed = snapshot(packetsSent = 150)
        m.onSample(3_000L, rx(resumed))
        assertNull(m.onDebugSnapshot(resumed).rtpSentDelta)
        val next = snapshot(packetsSent = 200)
        m.onSample(4_000L, rx(next))
        assertEquals(50L, m.onDebugSnapshot(next).rtpSentDelta)

        m.stop()
        assertNull(m.lastDebugFigure())
        m.start(5_000L)
        val restarted = snapshot(packetsSent = 250)
        m.onSample(6_000L, rx(restarted))
        assertNull(m.onDebugSnapshot(restarted).rtpSentDelta)
    }

    @Test
    fun micFlagsStayNullWhenTheEngineCannotReportThem() {
        val m = MediaHealthMonitor()
        m.start(0L)
        val first = snapshot(packetsSent = 10, micEnabled = null, microphoneMuted = null)
        m.onSample(1_000L, rx(first))
        val figure = m.onDebugSnapshot(first)
        assertNull(figure.micEnabled)
        assertNull(figure.microphoneMuted)
        assertNull(figure.rtpSentDelta)

        val second = snapshot(packetsSent = 20, micEnabled = null, microphoneMuted = null)
        m.onSample(2_000L, rx(second))
        assertEquals(10L, m.onDebugSnapshot(second).rtpSentDelta)
    }

    @Test
    fun snapshotCarriesMicFlagsAndDefaultsToNullForEnginesWithoutThem() {
        val linphone = snapshot(micEnabled = true, microphoneMuted = false)
        assertEquals(true, linphone.micEnabled)
        assertEquals(false, linphone.microphoneMuted)
        val baresip = snapshot()
        assertNull(baresip.micEnabled)
        assertNull(baresip.microphoneMuted)
    }

    @Test
    fun renderEmitsOnePlainKeyValueLineWithNullsPreserved() {
        assertEquals(
            "sip_media_sample state=ESTABLISHED rxPackets=12 rxBytes=345 rtcpActive=true " +
                "micEnabled=true micMuted=false rtpSentDelta=50",
            MediaDebugFigure(
                state = MediaHealthState.ESTABLISHED,
                rxPackets = 12L,
                rxBytes = 345L,
                rtcpActive = true,
                micEnabled = true,
                microphoneMuted = false,
                rtpSentDelta = 50L,
            ).render(),
        )
        assertEquals(
            "sip_media_sample state=UNSUPPORTED rxPackets=null rxBytes=null rtcpActive=null " +
                "micEnabled=null micMuted=null rtpSentDelta=null",
            MediaDebugFigure(
                state = MediaHealthState.UNSUPPORTED,
                rxPackets = null,
                rxBytes = null,
                rtcpActive = null,
                micEnabled = null,
                microphoneMuted = null,
                rtpSentDelta = null,
            ).render(),
        )
    }
}
