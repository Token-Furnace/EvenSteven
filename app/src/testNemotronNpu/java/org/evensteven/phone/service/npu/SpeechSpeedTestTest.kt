package org.evensteven.phone.service.npu

import java.io.File
import org.evensteven.phone.service.filetranscription.WavAudio
import org.evensteven.phone.service.npucaption.NpuModelPacks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The CPU speed test (#1543) against a pretend phone with a clock of its own. */
class SpeechSpeedTestTest {

    private var nowNs = 0L
    private var open = 0
    private var decoded = 0

    /** Time the pretend phone takes for one second of one person's speech, per round (0 = warm-up). */
    private var secondsPerSecond: (round: Int) -> Double = { 0.2 }
    private var round = -1
    private var made = 0

    private val clip = WavAudio(ShortArray(16_000 * 10), 16_000)

    private inner class PretendStream(private val mine: Int) : SpeechSpeedTest.Stream {
        override fun decode(samples: FloatArray, rateHz: Int) {
            decoded++
            nowNs += (samples.size * secondsPerSecond(mine) / rateHz * 1e9).toLong()
        }
        override fun text() = "round $mine"
        override fun release() { open-- }
    }

    private fun measure(cancelled: () -> Boolean = { false }) = SpeechSpeedTest.measure(
        clip,
        newStream = {
            if (made++ % 2 == 0) round++
            open++
            PretendStream(round)
        },
        nowNs = { nowNs },
        limit = 0.5,
        cancelled = cancelled,
    )

    @Test
    fun bothSidesCountAndTheLoadIsPerSecondOfTheCall() {
        val measured = measure()!!
        assertEquals(SpeechSpeedTest.ROUNDS, measured.loads.size)
        assertEquals(0.4, measured.load, 0.001)
        assertTrue(measured.fastEnough(0.401))
        assertFalse(measured.fastEnough(0.39))
        assertEquals(0, open)
    }

    @Test
    fun theWarmUpIsNotTimedAndTheBestRoundCounts() {
        secondsPerSecond = { round -> listOf(5.0, 0.3, 0.2, 0.25)[round] }
        val measured = measure()!!
        assertEquals(listOf(60L, 40L, 50L), measured.loads.map { Math.round(it * 100) })
        assertEquals(0.4, measured.load, 0.001)
    }

    @Test
    fun aMuchTooSlowPhoneIsGivenUpInTheFirstRound() {
        secondsPerSecond = { 3.0 }
        val measured = measure()!!
        assertEquals(1, measured.loads.size)
        assertFalse(measured.fastEnough(0.5))
        // Two warm-up steps and one timed step, both sides each.
        assertEquals(6, decoded)
        assertEquals(0, open)
    }

    /** The figures of 28 December 2026 that set the limit. */
    @Test
    fun theLimitTakesACoolS20AndRefusesASlowerPhone() {
        fun passes(load: Double) = SpeechSpeedTest.Measured(listOf(load), "").fastEnough()
        assertTrue(passes(0.33))
        assertFalse(passes(0.63))
        assertTrue(SpeechSpeedTest.clearlyTooSlow(0.63))
        // A warm S20: not passed, but not final either.
        assertFalse(SpeechSpeedTest.clearlyTooSlow(0.55))
    }

    @Test
    fun aCallStopsTheTestWithoutAResult() {
        assertNull(measure(cancelled = { decoded >= 6 }))
        assertEquals(6, decoded)
        assertEquals(0, open)
    }

    @Test
    fun theTextMustBeTheSpeechOfTheClip() {
        assertTrue(
            SpeechSpeedTest.understood(
                "Hello, this is a short test of speech on this phone. The weather is clear today, and the train " +
                    "leaves the station at 9:30. Please bring the blue folder with you.",
            ),
        )
        assertFalse(SpeechSpeedTest.understood(""))
        assertFalse(SpeechSpeedTest.understood("the the the phone"))
    }

    @Test
    fun theBundledClipIsReadable() {
        val audio = WavAudio.read(File("src/nemotronNpu/assets/" + SpeechSpeedTest.CLIP_ASSET))!!
        assertEquals(16_000, audio.rateHz)
        assertTrue(audio.samples.size in 16_000 * 9..16_000 * 10)
        assertTrue(audio.hasSound())
    }

    @Test
    fun aNewModelOrLimitIsANewQuestion() {
        val now = SpeechSpeedTest.subject(NpuModelPacks.CPU_35, 0.5)
        assertEquals(now, SpeechSpeedTest.subject(NpuModelPacks.CPU_35, 0.5))
        assertNotEquals(now, SpeechSpeedTest.subject(NpuModelPacks.CPU_35, 0.6))
        val changed = NpuModelPacks.CPU_35.copy(files = NpuModelPacks.CPU_35.files.map { it.copy(sha256 = "0") })
        assertNotEquals(now, SpeechSpeedTest.subject(changed, 0.5))
    }

    @Test
    fun aTimeTakenOnTheSmallCoresDoesNotCount() {
        assertTrue(SpeechSpeedTest.onSmallCoresOnly("/background\n"))
        assertTrue(SpeechSpeedTest.onSmallCoresOnly("/system-background"))
        assertFalse(SpeechSpeedTest.onSmallCoresOnly("/foreground"))
        assertFalse(SpeechSpeedTest.onSmallCoresOnly("/"))
        assertFalse(SpeechSpeedTest.onSmallCoresOnly(null))
    }
}
