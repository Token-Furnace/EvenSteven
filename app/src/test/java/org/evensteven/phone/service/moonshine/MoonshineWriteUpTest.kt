package org.evensteven.phone.service.moonshine

import java.io.IOException
import org.evensteven.phone.service.TimedPcm
import org.evensteven.phone.service.WriteUpResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834: a saved own side becomes final lines at the times they were said, or an honest failure. */
class MoonshineWriteUpTest {

    private val decoder = FakeMoonshineDecoder(FakeClock())
    private val engine = MoonshineWriteUp(decoder)

    private fun audio(tMs: Long, ms: Int, amplitude: Int = 10_000) =
        TimedPcm(tMs, ShortArray(ms * 16) { amplitude.toShort() })

    private fun transcribe(vararg audio: TimedPcm, cancelled: () -> Boolean = { false }) =
        engine.transcribe(audio.asSequence(), cancelled)

    private fun WriteUpResult.lines() = (this as WriteUpResult.Done).lines.map { it.tMs to it.text }

    /** One line per stream; its text is complete only when the stream stops. */
    private fun oneLinePerStream() {
        var open = -1L
        decoder.script = { d, _ -> if (open < 0) open = d.emitStarted("part ${d.startCount}") }
        decoder.onStop = { d ->
            if (open >= 0) d.emitCompleted(open, "line ${d.startCount}")
            open = -1L
        }
    }

    @Test
    fun linesCarryTheTimeTheirSpeechStarted() {
        oneLinePerStream()
        val result = transcribe(
            audio(1_000, 2_000), audio(3_000, 3_040, amplitude = 0), audio(6_040, 1_000), // silence, whole blocks
            audio(20_000, 990), // skipped audio
        )
        assertEquals(listOf(1_000L to "line 1", 6_040L to "line 2", 20_000L to "line 3"), result.lines())
        assertEquals(1, decoder.freeCount)
    }

    @Test
    fun aShortPauseDoesNotSplitTheLine() {
        oneLinePerStream()
        val result = transcribe(audio(0, 1_000), audio(1_000, 800, amplitude = 0), audio(1_800, 1_000))
        assertEquals(listOf(0L to "line 1"), result.lines())
    }

    @Test
    fun aLaterLineOfTheSameStreamHasItsOwnTime() {
        decoder.script = { d, _ ->
            when (d.feeds) {
                3 -> d.emitCompleted(1L, "first")
                11 -> d.emitStarted("second", lineId = 2L)
            }
        }
        assertEquals(listOf(500L to "first", 1_300L to "second"), transcribe(audio(500, 1_600)).lines())
    }

    @Test
    fun allAudioIsDecodedWhateverTheSizeOfItsParts() {
        transcribe(*Array(100) { audio(it * 25L, 25) })
        assertEquals(100L * 25 * 16, decoder.fedSamples)
        assertEquals("one stream", 1, decoder.startCount)
    }

    @Test
    fun silenceIsNotDecodedAndIsNoFailure() {
        assertEquals(emptyList<Pair<Long, String>>(), transcribe(audio(0, 5_000, amplitude = 0)).lines())
        assertEquals(0, decoder.feeds)
    }

    @Test
    fun speechWithoutTextIsReportedAsUnheard() {
        val result = transcribe(
            // Whole blocks; the silence is long enough to end the stream after the gate's hangover.
            audio(1_000, 1_920), audio(2_920, 1_280, amplitude = 0), // no text
            audio(4_200, 480), audio(4_680, 1_280, amplitude = 0), // too short to be lost words
        ) as WriteUpResult.Done
        assertEquals(emptyList<Pair<Long, String>>(), result.lines())
        val gateOpenMs = MoonshineConfig().run { gateHangoverMs / chunkMs * chunkMs }
        assertEquals(listOf(1_000L..2_920L + gateOpenMs), result.unheard)
    }

    @Test
    fun speechWithTextIsNotUnheard() {
        oneLinePerStream()
        assertEquals(emptyList<LongRange>(), (transcribe(audio(0, 3_000)) as WriteUpResult.Done).unheard)
    }

    @Test
    fun everyKindOfFailureIsAFailure() {
        fun failed(change: FakeMoonshineDecoder.() -> Unit): String {
            val broken = FakeMoonshineDecoder(FakeClock()).apply(change)
            val result = MoonshineWriteUp(broken).transcribe(sequenceOf(audio(0, 2_000)), { false })
            return (result as WriteUpResult.Failed).reason
        }
        assertEquals("IllegalStateException", failed { failCreate = true })
        assertEquals("IllegalStateException", failed { failStart = true })
        assertEquals("IllegalStateException", failed { script = { d, _ -> if (d.feeds == 9) error("said words") } })
        assertEquals("oom", failed { script = { d, _ -> d.listener?.invoke(MoonshineEvent.Error("oom")) } })
        assertEquals("IllegalStateException", failed { onStop = { error("stop") } })
        val unreadable = sequence { yield(audio(0, 500)); throw IOException("damaged") }
        assertEquals("IOException", (engine.transcribe(unreadable) { false } as WriteUpResult.Failed).reason)
    }

    @Test
    fun cancelStopsBetweenTwoBlocks() {
        val result = transcribe(audio(0, 10_000), cancelled = { decoder.feeds >= 5 })
        assertTrue(result is WriteUpResult.Cancelled)
        assertEquals(5, decoder.feeds)
        assertEquals("the stream is released", 1, decoder.freeCount)
        assertEquals("without one more pass", 0, decoder.stopCount)
    }
}
