package org.evensteven.phone.sip

import org.evensteven.phone.model.VideoFlow
import org.evensteven.phone.model.VideoStreamStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoHealthMonitorTest {

    // ---- VideoFrameProbe

    private var now = 0L

    private fun VideoFrameProbe.frame(waitMs: Long) {
        onRequested(now)
        now += waitMs
        onDecoded(now)
        now += VideoFrameProbe.REQUEST_INTERVAL_MS
    }

    @Test
    fun `steady video has no freeze`() {
        val probe = VideoFrameProbe()
        repeat(100) { probe.frame(40) }
        assertEquals(VideoFlow(100, 0, 0, 0, 0), probe.flow(now))
    }

    @Test
    fun `a long wait is one freeze with its length`() {
        val probe = VideoFrameProbe()
        repeat(20) { probe.frame(40) }
        probe.frame(3_000)
        repeat(5) { probe.frame(40) }
        probe.frame(700)
        val flow = probe.flow(now)
        assertEquals(2, flow.freezeCount)
        assertEquals(3_700, flow.frozenMs)
        assertEquals(3_000, flow.longestFreezeMs)
    }

    @Test
    fun `a freeze that is still going on is counted once`() {
        val probe = VideoFrameProbe()
        repeat(20) { probe.frame(40) }
        probe.onRequested(now)
        probe.onRequested(now + 900) // asking again must not restart the clock
        assertEquals(1, probe.flow(now + 1_000).freezeCount)
        assertEquals(4_000, probe.flow(now + 4_000).longestFreezeMs)
        probe.onDecoded(now + 5_000)
        assertEquals(VideoFlow(21, 0, 1, 5_000, 5_000), probe.flow(now + 5_000))
    }

    @Test
    fun `one picture per second is slow, not frozen`() {
        val probe = VideoFrameProbe()
        repeat(30) { probe.frame(800) }
        assertEquals(0, probe.flow(now).freezeCount)
    }

    @Test
    fun `short hiccups below half a second are not counted`() {
        val probe = VideoFrameProbe()
        repeat(20) { probe.frame(40) }
        probe.frame(499)
        assertEquals(0, probe.flow(now).freezeCount)
    }

    @Test
    fun `time on hold or off screen is no freeze`() {
        val probe = VideoFrameProbe()
        repeat(20) { probe.frame(40) }
        probe.onRequested(now)
        probe.pause()
        now += 60_000
        repeat(6) { probe.frame(40) }
        assertEquals(0, probe.flow(now).freezeCount)
    }

    // ---- PictureFacts

    @Test
    fun `black and nearly black pictures are black`() {
        assertTrue(PictureFacts.of(IntArray(1024) { 0xFF000000.toInt() })!!.black)
        assertTrue(PictureFacts.of(IntArray(1024) { 0xFF101010.toInt() })!!.black)
    }

    @Test
    fun `a small bright part is enough for not black`() {
        val pixels = IntArray(1024) { if (it < 40) 0xFF808080.toInt() else 0xFF000000.toInt() }
        assertFalse(PictureFacts.of(pixels)!!.black)
    }

    @Test
    fun `the fingerprint follows the content`() {
        val one = IntArray(1024) { it }
        val other = one.copyOf().also { it[500] = 7 }
        assertEquals(PictureFacts.of(one), PictureFacts.of(one.copyOf()))
        assertNotEquals(PictureFacts.of(one)!!.fingerprint, PictureFacts.of(other)!!.fingerprint)
        assertEquals(null, PictureFacts.of(IntArray(0)))
    }

    // ---- VideoHealthMonitor

    private val monitor = VideoHealthMonitor()
    private var t = 0L
    private var packets = 0L
    private var frames = 0L

    private fun tick(
        waitingMs: Long = 0,
        decoding: Boolean = true,
        receiving: Boolean = true,
        picture: PictureFacts? = null,
        expected: Boolean = true,
        flow: Boolean = true,
    ): VideoHealthState {
        t += 1_000
        if (receiving) packets += 50
        if (decoding) frames += 4
        val stats = VideoStreamStats(
            packets, 0, 0f, 0f, 0f, 0f, 0f,
            flow = if (flow) VideoFlow(frames, waitingMs, 0, 0, 0) else null,
        )
        monitor.onSample(t, expected, stats, picture)
        return monitor.state
    }

    private fun moving(n: Int) = repeat(n) { tick(picture = PictureFacts(100, false, it)) }

    @Test
    fun `moving picture`() {
        moving(30)
        assertEquals(VideoHealthState.MOVING, monitor.state)
    }

    @Test
    fun `frozen while packets still come is a decoding stall`() {
        moving(5)
        tick(waitingMs = 1_000, decoding = false)
        assertEquals(VideoHealthState.MOVING, monitor.state)
        tick(waitingMs = 2_000, decoding = false)
        assertEquals(VideoHealthState.FROZEN, monitor.state)
        assertEquals(VideoStallCause.NOT_DECODED, monitor.cause)
        assertEquals("sip_video_health state=frozen cause=not_decoded", monitor.render())
        tick()
        assertEquals(VideoHealthState.MOVING, monitor.state)
        assertEquals(VideoStallCause.NONE, monitor.cause)
    }

    @Test
    fun `frozen without packets names the missing packets`() {
        moving(5)
        repeat(3) { tick(waitingMs = 1_000L * (it + 1), decoding = false, receiving = false) }
        assertEquals(VideoHealthState.FROZEN, monitor.state)
        assertEquals(VideoStallCause.NO_PACKETS, monitor.cause)
    }

    @Test
    fun `never a first picture`() {
        repeat(5) { tick(decoding = false, waitingMs = t) }
        assertEquals(VideoHealthState.STARTING, monitor.state)
        tick(decoding = false, waitingMs = t)
        assertEquals(VideoHealthState.NO_PICTURE, monitor.state)
    }

    @Test
    fun `an empty view before the first picture is not a black picture`() {
        repeat(5) { tick(decoding = false, waitingMs = t, picture = PictureFacts(0, true, 1)) }
        tick(picture = PictureFacts(0, true, 1))
        assertEquals(VideoHealthState.MOVING, monitor.state)
    }

    @Test
    fun `black although pictures are decoded`() {
        moving(5)
        repeat(3) { tick(picture = PictureFacts(0, true, 1)) }
        assertEquals(VideoHealthState.BLACK, monitor.state)
        tick(picture = PictureFacts(90, false, 2))
        assertEquals(VideoHealthState.MOVING, monitor.state)
    }

    @Test
    fun `the same picture for ten seconds is unchanged, not frozen`() {
        repeat(12) { tick(picture = PictureFacts(90, false, 5)) }
        assertEquals(VideoHealthState.UNCHANGED, monitor.state)
    }

    @Test
    fun `frozen wins over black and unchanged`() {
        repeat(15) { tick(picture = PictureFacts(0, true, 1)) }
        tick(waitingMs = 2_500, decoding = false, picture = PictureFacts(0, true, 1))
        assertEquals(VideoHealthState.FROZEN, monitor.state)
    }

    @Test
    fun `hold ends the judgement and a new start is judged afresh`() {
        moving(5)
        tick(waitingMs = 5_000, decoding = false)
        assertEquals(VideoHealthState.NOT_EXPECTED, tick(expected = false))
        assertEquals(VideoHealthState.STARTING, tick(decoding = false))
    }

    @Test
    fun `without frame evidence no claim is made`() {
        repeat(20) { assertEquals(VideoHealthState.NOT_EXPECTED, tick(flow = false)) }
    }

    @Test
    fun `only a change is reported`() {
        val stats = VideoStreamStats(1, 0, 0f, 0f, 0f, 0f, 0f, flow = VideoFlow(1, 0, 0, 0, 0))
        assertTrue(monitor.onSample(1, true, stats, null))
        assertFalse(monitor.onSample(2, true, stats, null))
        assertTrue(monitor.onSample(3, false, null, null))
        assertFalse(monitor.onSample(4, false, null, null))
    }
}
