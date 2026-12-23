package org.evensteven.phone.service.moonshine

import org.evensteven.phone.data.TranscriptSanitizer
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.service.CaptionStore
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #834: a phone that cannot keep up loses audio, and the SAVED transcript must
 * show where. Runs the real decoder core into the real [CaptionStore] and reads
 * the rows back the way the transcript sheet orders them.
 */
class LegDecoderCoreLostAudioGapTest {

    private val clock = FakeClock()
    private var generation = 1L
    private val store = CaptionStore(
        callKey = "call-1",
        connectElapsedMs = 0L,
        currentGeneration = { generation },
        onUpdate = {},
    )
    private val decoder = FakeMoonshineDecoder(clock)
    private val chunks = ChunkBuilder()
    private val core = LegDecoderCore(PcmTapDirection.NEAR, store, decoder, MoonshineConfig(), clock::read)

    private fun push(n: Int) = repeat(n) { core.pushPcm(chunks.chunk()) }

    private fun step(n: Int = 1) = repeat(n) { core.step() }

    private fun saved(): List<String> =
        TranscriptSanitizer.sanitize(store.persistedSegments()).segments
            .sortedWith(compareBy({ it.tMs }, { it.seq }))
            .map { if (it.kind == CaptionKind.GAP) "[gap]" else it.text }

    /** One line opens on the first decoded chunk and stays open. */
    private fun openOneLine() {
        var line = -1L
        decoder.script = { d, _ -> if (line < 0) line = d.emitStarted("last words") }
    }

    private fun overloadUntilPaused() {
        push(72)
        step()
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
    }

    @Test
    fun theGapOfAPauseFollowsTheLastWordsBeforeIt() {
        openOneLine()
        core.start()
        push(1); step()
        decoder.costPerFeedMs = 120 // slower than real time, as on the S20
        push(45) // behind, but nothing evicted: only the pause ends the line
        repeat(40) { push(1); step() }
        assertEquals(LegDecoderCore.PauseState.PAUSED, core.pauseState())
        assertEquals(0L, core.overflowEventCount())
        core.requestStop()
        core.finishOnDecoderThread()
        assertEquals(listOf("last words", "[gap]"), saved())
    }

    @Test
    fun aPauseIsMarkedEvenAfterASeamGapWithALaterTime() {
        core.start()
        push(1); step()
        // The seam stamps live time; the decoder is still seconds behind it.
        store.onGap(CaptionKey(1L, PcmTapDirection.NEAR, 0L, 0, 60_000L), "MUTE", spanMs = 100L)
        store.onFinal(CaptionKey(1L, PcmTapDirection.NEAR, 5L, 0, 60_000L), "after mute")
        overloadUntilPaused()
        assertEquals(listOf("[gap]", "after mute", "[gap]"), saved())
    }

    @Test
    fun aPauseThatBeganInAnOlderGenerationIsMarkedInTheNewOne() {
        core.start()
        push(1); step()
        generation = 2L // hold/resume while the decoder still works on old audio
        overloadUntilPaused()
        assertEquals("the store drops the stale gap", emptyList<String>(), saved())
        chunks.generation = 2L
        push(50); step(50)
        assertEquals(listOf("[gap]"), saved())
    }

    @Test
    fun audioEvictedWithoutAPauseIsMarkedOnce() {
        core.start()
        push(1); step()
        push(52); step(52) // 2 evicted: below the pause trigger
        assertEquals(LegDecoderCore.PauseState.RUNNING, core.pauseState())
        assertEquals(listOf("[gap]"), saved())
    }

    @Test
    fun anEvictionInsideAnOpenLineIsMarkedAfterItsWords() {
        openOneLine()
        core.start()
        push(1); step()
        push(51); step(51) // 1 evicted: no reset, the line stays open
        assertEquals(emptyList<String>(), saved())
        core.requestStop()
        core.finishOnDecoderThread()
        assertEquals(listOf("last words", "[gap]"), saved())
    }

    @Test
    fun theGapComesBeforeALineThatOpensRightAfterTheLoss() {
        val lines = ArrayDeque(listOf("before", "after"))
        var startsSeen = 0
        decoder.script = { d, _ ->
            if (d.startCount > startsSeen) { // a fresh stream opens a new line
                startsSeen = d.startCount
                lines.removeFirstOrNull()?.let { d.emitStarted(it) }
            }
        }
        core.start()
        push(1); step()
        push(53); step(53) // 3 evicted: the jump ends the first line
        core.requestStop()
        core.finishOnDecoderThread()
        assertEquals(listOf("before", "[gap]", "after"), saved())
    }

    @Test
    fun evictionsOnEveryStepOfTheStartupBacklogAreOneGap() {
        decoder.ready = false
        core.start()
        push(290)
        decoder.ready = true // slow phone: 3 chunks arrive per chunk decoded
        repeat(200) { step(); push(3) }
        assertTrue(core.overflowEventCount() > 100L)
        assertEquals(LegDecoderCore.PauseState.RUNNING, core.pauseState())
        assertEquals(1, store.persistedSegments().size)
    }

    @Test
    fun anEvictionIsNeverMergedIntoAGapOfAnOlderGeneration() {
        core.start()
        push(1); step()
        generation = 2L // captions off and on while old audio is still queued
        push(52); step(52)
        assertEquals("the store drops the stale gap", emptyList<String>(), saved())
        chunks.generation = 2L
        push(52); step(52)
        assertEquals(listOf("[gap]"), saved())
    }

    @Test
    fun evictedSilenceIsNoLoss() {
        core.start()
        push(1); step()
        repeat(4) { core.pushPcm(chunks.chunk(silence = true)) }
        push(50); step(50) // the 4 silent chunks are evicted
        assertEquals(4L, core.overflowEventCount())
        assertEquals(emptyList<String>(), saved())
    }

    @Test
    fun noGapWhenNothingIsLost() {
        openOneLine()
        core.start()
        repeat(100) { push(1); step() }
        core.requestStop()
        core.finishOnDecoderThread()
        assertEquals(listOf("last words"), saved())
    }
}
