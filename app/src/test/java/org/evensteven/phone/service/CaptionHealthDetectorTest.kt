package org.evensteven.phone.service

import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #834 audio-health detector: sustained speech with no text alarms once per
 * episode; text re-arms; silence does not. Sustain is sample-counted, so the
 * fake clock only places the reported window.
 */
class CaptionHealthDetectorTest {

    private val alarms = mutableListOf<LegAudioHealthAlarm>()
    private var nowMs = 0L

    private fun detector(): CaptionHealthDetector = CaptionHealthDetector(
        nowMs = { nowMs },
        onSpeechNoText = { alarms.add(it) },
    )

    /** 100 ms of constant-amplitude PCM16 at [dbfs] (RMS == amplitude). */
    private fun chunk(dbfs: Double = -30.0, samples: Int = 1600): ShortArray {
        val amp = (32768.0 * Math.pow(10.0, dbfs / 20.0)).toInt().coerceIn(1, 32767).toShort()
        return ShortArray(samples) { amp }
    }

    /** Feeds [durationMs] of 100 ms speech chunks starting at [fromMs]. */
    private fun feed(
        d: CaptionHealthDetector,
        direction: PcmTapDirection = PcmTapDirection.NEAR,
        fromMs: Long,
        durationMs: Long,
        dbfs: Double = -30.0,
    ) {
        var t = fromMs
        val end = fromMs + durationMs
        while (t < end) {
            d.onAudio(direction, chunk(dbfs), t)
            t += 100
        }
    }

    @Test
    fun silenceOnly_noAlarm() {
        val d = detector()
        feed(d, fromMs = 0, durationMs = 10_000, dbfs = -70.0)
        assertTrue(alarms.isEmpty())
    }

    @Test
    fun belowHysteresisBand_neverStartsARun() {
        val d = detector()
        feed(d, fromMs = 0, durationMs = 10_000, dbfs = -47.0)
        assertTrue(alarms.isEmpty())
    }

    @Test
    fun threeSecondsOfSpeech_noText_alarmsExactlyOnce() {
        val d = detector()
        feed(d, fromMs = 1_000, durationMs = 2_900)
        assertTrue("must not alarm before 3 s", alarms.isEmpty())
        feed(d, fromMs = 3_900, durationMs = 100)
        assertEquals(1, alarms.size)
        val alarm = alarms.single()
        assertEquals(PcmTapDirection.NEAR, alarm.direction)
        assertEquals(1_000L, alarm.windowStartMs)
        assertEquals(3_900L, alarm.windowEndMs)
        assertEquals(-30.0f, alarm.rmsDbfs, 0.5f)
        assertEquals(0, alarm.gapCount)
        assertEquals(0L, alarm.droppedMs)
    }

    @Test
    fun continuingSpeech_doesNotRepeatTheAlarm() {
        val d = detector()
        feed(d, fromMs = 0, durationMs = 13_000)
        assertEquals(1, alarms.size)
    }

    @Test
    fun textBeforeTheRun_doesNotSuppressALaterRun() {
        val d = detector()
        nowMs = 500
        d.onText(PcmTapDirection.NEAR)
        feed(d, fromMs = 1_000, durationMs = 5_000)
        // The new run has no text in its own window: it still alarms.
        assertEquals(1, alarms.size)
        assertEquals(1_000L, alarms.single().windowStartMs)
    }

    @Test
    fun oneEarlyPartialDoesNotImmuniseAWedgedEngine() {
        val d = detector()
        feed(d, fromMs = 0, durationMs = 1_000) // speech
        nowMs = 500
        d.onText(PcmTapDirection.NEAR) // one partial, then the engine wedges
        feed(d, fromMs = 1_100, durationMs = 3_000)
        assertEquals("3 s of speech after the last text must alarm", 1, alarms.size)
        assertEquals(500L, alarms.single().windowStartMs)
    }

    @Test
    fun textAfterTheAlarm_reArmsForTheNextRun() {
        val d = detector()
        feed(d, fromMs = 0, durationMs = 3_100)
        assertEquals(1, alarms.size)
        nowMs = 3_200
        d.onText(PcmTapDirection.NEAR)
        feed(d, fromMs = 3_300, durationMs = 100, dbfs = -70.0) // silence ends the run
        feed(d, fromMs = 3_400, durationMs = 3_000)
        assertEquals(2, alarms.size)
        assertEquals(3_400L, alarms[1].windowStartMs)
    }

    @Test
    fun silenceAfterTheAlarm_doesNotReArm() {
        val d = detector()
        feed(d, fromMs = 0, durationMs = 3_100)
        assertEquals(1, alarms.size)
        feed(d, fromMs = 3_200, durationMs = 5_000, dbfs = -70.0)
        feed(d, fromMs = 8_300, durationMs = 3_100)
        assertEquals("one alarm per episode until text re-arms", 1, alarms.size)
    }

    @Test
    fun gapsDuringTheWindowAreCarriedOnTheAlarm() {
        val d = detector()
        feed(d, fromMs = 0, durationMs = 1_000)
        d.onGap(PcmTapDirection.NEAR, droppedMs = 200)
        d.onGap(PcmTapDirection.NEAR, droppedMs = 150)
        feed(d, fromMs = 1_100, durationMs = 2_000)
        val alarm = alarms.single()
        assertEquals(2, alarm.gapCount)
        assertEquals(350L, alarm.droppedMs)
    }

    @Test
    fun gapOutsideASpeechRun_isNotAttributed() {
        val d = detector()
        d.onGap(PcmTapDirection.NEAR, droppedMs = 999)
        feed(d, fromMs = 0, durationMs = 3_100)
        assertEquals(0, alarms.single().gapCount)
    }

    @Test
    fun legsAreIndependent() {
        val d = detector()
        // FAR keeps producing text (one per second) inside its speech run;
        // NEAR does not. Only NEAR may alarm.
        var t = 0L
        while (t < 3_100) {
            d.onAudio(PcmTapDirection.FAR, chunk(), t)
            if (t % 1_000 == 0L) {
                nowMs = t
                d.onText(PcmTapDirection.FAR)
            }
            t += 100
        }
        feed(d, PcmTapDirection.NEAR, fromMs = 0, durationMs = 3_100)
        assertEquals(listOf(PcmTapDirection.NEAR), alarms.map { it.direction })
    }

    @Test
    fun hysteresisBandKeepsAnActiveRun() {
        val d = detector()
        feed(d, fromMs = 0, durationMs = 1_000, dbfs = -30.0)
        feed(d, fromMs = 1_100, durationMs = 1_000, dbfs = -47.0) // between: kept
        feed(d, fromMs = 2_100, durationMs = 1_000, dbfs = -30.0)
        assertEquals(1, alarms.size)
    }

    @Test
    fun resetForgetsRunsAndAlarms() {
        val d = detector()
        feed(d, fromMs = 0, durationMs = 3_100)
        assertEquals(1, alarms.size)
        d.reset()
        feed(d, fromMs = 5_000, durationMs = 3_000)
        assertEquals("reset clears the episode", 2, alarms.size)
    }

    @Test
    fun clockGoingBackwards_doesNotCrashOrInvertTheWindow() {
        val d = detector()
        d.onAudio(PcmTapDirection.NEAR, chunk(), 1_000)
        feed(d, fromMs = 500, durationMs = 3_000)
        val alarm = alarms.single()
        assertTrue(alarm.windowEndMs >= alarm.windowStartMs)
    }
}
