package org.evensteven.phone.service.nemotron

import java.util.concurrent.atomic.AtomicInteger
import org.evensteven.phone.service.moonshine.MoonshineDecoder
import org.evensteven.phone.service.moonshine.MoonshineEvent
import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #834 Task A: the Nemotron verdicts. Each side runs on its own thread with
 * its own fake clock, as in MoonshineSpeedCheckTest; the combined limit is
 * near RTF + far RTF under 0.7 while both sides decode together.
 */
class NemotronSpeedCheckTest {

    private val clocks = ThreadLocal.withInitial { FakeClock() }
    private val sidesDone = AtomicInteger()
    private val sideStarts = mutableListOf<Int>()
    private val decodersMade = AtomicInteger()

    private class FakeClock {
        private var now = 0L
        fun advance(ms: Long) {
            now += ms
        }
        fun read(): Long = now
    }

    /** A pass on every third call, as with the 200 ms update interval of the library. */
    private inner class Side(val rtf: Double, val text: String = "words") : MoonshineDecoder {
        private lateinit var listener: (MoonshineEvent) -> Unit
        private var calls = 0

        override fun setEventListener(listener: (MoonshineEvent) -> Unit) {
            this.listener = listener
        }

        override fun createStream() = 1
        override fun startStream(handle: Int) = Unit
        override fun stopStream(handle: Int) = Unit
        override fun freeStream(handle: Int) = Unit

        override fun addAudio(handle: Int, pcm16: ShortArray, sampleRateHz: Int) {
            if (++calls % 3 != 0) return
            clocks.get().advance((240 * rtf).toLong())
            listener(MoonshineEvent.LineTextChanged(1L, text))
        }
    }

    private fun run(
        nearRtf: Double,
        farRtf: Double,
        farText: String = "words",
        timeoutMs: Long = 20_000,
        tooHot: () -> Boolean = { false },
        cancelled: () -> Boolean = { false },
    ): NemotronSpeedCheck.Verdict = NemotronSpeedCheck(
        speech = ShortArray(5 * 16_000) { 5_000 },
        decoders = { direction ->
            decodersMade.incrementAndGet()
            if (direction == PcmTapDirection.NEAR) Side(nearRtf) else Side(farRtf, farText)
        },
        nowMs = { clocks.get().read() },
        tooHot = tooHot,
        onSideDone = { sidesDone.incrementAndGet() },
        onRunStart = { sideStarts += it },
    ).run(timeoutMs, cancelled)

    @Test
    fun fastOnlyWhenBothSidesTogetherStayUnderTheLimit() {
        assertEquals(NemotronSpeedCheck.Verdict.FAST_BOTH, run(0.3, 0.3))
        assertEquals(listOf(2), sideStarts)
        assertEquals(2, decodersMade.get())
        assertEquals("each side given back once", 2, sidesDone.get())
    }

    @Test
    fun eachSideUnderTheLimitAloneIsNotEnoughTogether() {
        // 0.5 + 0.5 passes Moonshine's per-side limit but not the combined
        // 0.7, so the check probes the far side alone: usable on one side.
        assertEquals(NemotronSpeedCheck.Verdict.ONE_SIDE_ONLY, run(0.5, 0.5))
        assertEquals(listOf(2, 1), sideStarts)
        assertEquals("both pass plus the one-side probe", 3, decodersMade.get())
        assertEquals(3, sidesDone.get())
    }

    @Test
    fun tooSlowEvenForOneSideIsItsOwnVerdict() {
        assertEquals(NemotronSpeedCheck.Verdict.TOO_SLOW_ONE_SIDE, run(0.9, 0.9))
        assertEquals(listOf(2, 1), sideStarts)
    }

    @Test
    fun noTextProvesNothingAndNeedsNoProbe() {
        assertEquals(NemotronSpeedCheck.Verdict.UNKNOWN, run(0.1, 0.1, farText = " "))
        assertEquals(listOf(2), sideStarts)
    }

    @Test
    fun cancelledOrHotAtTheStartMeasuresNothing() {
        assertEquals(
            NemotronSpeedCheck.Verdict.UNKNOWN,
            run(0.1, 0.1, cancelled = { true }),
        )
        assertEquals(0, decodersMade.get())
        assertTrue(sideStarts.isEmpty())
        assertEquals(
            NemotronSpeedCheck.Verdict.UNKNOWN,
            run(0.1, 0.1, tooHot = { true }),
        )
        assertEquals(0, decodersMade.get())
        assertTrue(sideStarts.isEmpty())
        assertEquals(0, sidesDone.get())
    }
}
