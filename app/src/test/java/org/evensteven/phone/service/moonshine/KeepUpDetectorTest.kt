package org.evensteven.phone.service.moonshine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DESIGN-B 9.1 E at detector level: window RTF edges, the 2 s sustain,
 * occupancy conjunction, overflow-rate trigger, 3 s clear hold and the
 * anti-flap record. RTF is processing-seconds per audio-second (> 1 = too
 * slow), matching DESIGN-B 6.3's normative thresholds.
 */
class KeepUpDetectorTest {

    private val clock = FakeClock()
    private val config = MoonshineConfig()
    private val detector = KeepUpDetector(config, clock::read)

    private fun pass(audioSec: Double = 0.08, wallSec: Double) {
        detector.onPass(audioSec, wallSec)
        clock.advance((wallSec * 1000).toLong())
    }

    @Test
    fun rtfExactlyOneIsNotFlagged() {
        detector.onOccupancy(0.9)
        repeat(30) { pass(wallSec = 0.08) }
        assertEquals(1.0, detector.windowRtf(), 1e-9)
        assertFalse("strict > avoids flagging exactly real time", detector.shouldTrigger())
    }

    @Test
    fun sustainedRtfNeedsTwoSeconds() {
        detector.onOccupancy(0.8)
        // The real loop evaluates the detector after every pass; do the same
        // so the sustained timer starts at the first slow pass.
        repeat(16) {
            pass(wallSec = 0.12) // 1.92 s
            assertFalse(detector.shouldTrigger())
        }
        pass(wallSec = 0.12) // 2.04 s
        assertFalse(detector.shouldTrigger())
        pass(wallSec = 0.12) // 2.16 s
        assertTrue(detector.shouldTrigger())
    }

    @Test
    fun occupancyIsConjunctive() {
        detector.onOccupancy(0.5)
        repeat(30) {
            pass(wallSec = 0.12)
            assertFalse(
                "RTF alone must not pause while the queue is not backing up",
                detector.shouldTrigger(),
            )
        }
    }

    @Test
    fun overflowRateTriggers() {
        detector.onOverflowSnapshot(totalEvents = 4, totalDroppedSamples = 4 * 1280L, sampleRateHz = 16_000)
        assertFalse(detector.overflowTriggered())
        detector.onOverflowSnapshot(totalEvents = 5, totalDroppedSamples = 5 * 1280L, sampleRateHz = 16_000)
        assertTrue("5 x 80 ms in the window", detector.overflowTriggered())
    }

    @Test
    fun droppedAudioTriggers() {
        detector.onOverflowSnapshot(totalEvents = 1, totalDroppedSamples = 0, sampleRateHz = 16_000)
        assertFalse(detector.overflowTriggered())
        detector.onOverflowSnapshot(totalEvents = 1, totalDroppedSamples = 8000, sampleRateHz = 16_000)
        assertTrue("0.5 s dropped in the window", detector.overflowTriggered())
    }

    @Test
    fun clearNeedsThreeSecondHold() {
        detector.onOccupancy(0.1)
        repeat(20) { pass(wallSec = 0.04) } // good passes, 0.8 s
        assertFalse(detector.shouldClear())
        repeat(80) { pass(wallSec = 0.04) } // 3.2 s more
        assertTrue("3 s of RTF < 0.7 and occupancy < 25%", detector.shouldClear())
    }

    @Test
    fun clearResetsWhenConditionBreaks() {
        detector.onOccupancy(0.1)
        repeat(20) { pass(wallSec = 0.04) }
        pass(wallSec = 0.20) // one slow pass breaks the hold
        repeat(20) { pass(wallSec = 0.04) }
        assertFalse(detector.shouldClear())
    }

    @Test
    fun antiFlapAfterTwoDetections() {
        assertFalse(detector.noteDetection())
        clock.advance(5_000)
        assertTrue("second detection inside 10 s locks", detector.noteDetection())
        assertTrue(detector.isAntiFlapLocked())
    }

    // ------------------------------------------------------------------
    // RTF report (the snapshot half of 6.2; detection stays window-only)
    // ------------------------------------------------------------------

    @Test
    fun rtfSnapshotIsNullBeforeAnyPass() {
        assertNull(detector.rtfSnapshot())
    }

    @Test
    fun rtfSnapshotReportsWholeCallDistribution() {
        // 10 passes at RTF 0.5 and 10 at RTF 1.5: aggregate wall/audio = 1.0.
        repeat(10) { pass(wallSec = 0.04) }
        repeat(10) { pass(wallSec = 0.12) }
        val snapshot = detector.rtfSnapshot()!!
        assertEquals(20L, snapshot.passes)
        assertEquals(1.6, snapshot.audioSec, 1e-9)
        assertEquals(1.6, snapshot.wallSec, 1e-9)
        assertEquals(1.0, snapshot.rtf, 1e-9)
        assertEquals(1.5, snapshot.max, 1e-9)
        assertEquals(0.5, snapshot.p50, 1e-9)
        assertEquals(1.5, snapshot.p95, 1e-9)
    }

    @Test
    fun rtfSnapshotSurvivesTheDetectionWindowReset() {
        repeat(10) { pass(wallSec = 0.12) }
        detector.noteDetection() // clears the 2 s detection window, not the report
        assertEquals(0.0, detector.windowRtf(), 1e-9)
        assertEquals(10L, detector.rtfSnapshot()!!.passes)
    }
}
