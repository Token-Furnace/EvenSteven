package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #834 RTF telemetry at the two-leg core: each leg reports its own
 * measurement and the combined headroom metric is their sum - no cross-leg
 * bleed, and an unmeasured leg stays null.
 */
class MoonshineBackendCoreTest {

    private val clock = FakeClock()

    @Test
    fun rtfSnapshotMapsEachLegSeparately() {
        val nearDecoder = FakeMoonshineDecoder(clock, PcmTapDirection.NEAR).apply { costPerFeedMs = 40 }
        val farDecoder = FakeMoonshineDecoder(clock, PcmTapDirection.FAR).apply { costPerFeedMs = 80 }
        val core = MoonshineBackendCore(
            sink = RecordingCaptionSink(),
            decoderFactory = { direction ->
                if (direction == PcmTapDirection.NEAR) nearDecoder else farDecoder
            },
            nowMs = clock::read,
        )
        assertNull(core.rtfSnapshot().near)
        assertNull(core.rtfSnapshot().far)
        core.start()

        val nearChunks = ChunkBuilder(PcmTapDirection.NEAR)
        val farChunks = ChunkBuilder(PcmTapDirection.FAR)
        repeat(4) { core.pushPcm(nearChunks.chunk()) }
        repeat(4) { core.step(PcmTapDirection.NEAR) }
        repeat(2) { core.pushPcm(farChunks.chunk()) }
        repeat(2) { core.step(PcmTapDirection.FAR) }

        val snapshot = core.rtfSnapshot()
        // 80 ms audio per chunk: 40 ms wall -> 0.5 near, 80 ms wall -> 1.0 far.
        assertEquals(0.5, snapshot.near!!.rtf, 1e-9)
        assertEquals(1.0, snapshot.far!!.rtf, 1e-9)
        assertEquals(1.5, snapshot.combined!!, 1e-9)
    }
}
