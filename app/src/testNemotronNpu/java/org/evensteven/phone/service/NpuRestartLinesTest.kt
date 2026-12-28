package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.service.moonshine.MoonshineBackendCore
import org.evensteven.phone.service.nemotron.NemotronTuning
import org.evensteven.phone.service.nemotron.NpuRetryPolicy
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.PcmTapDirection.FAR
import org.evensteven.phone.sip.PcmTapDirection.NEAR
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #834, seen on the S25: the `:npu` process ended in a call, came back after
 * 1.5 s, and one side showed only its third new line, the other side nothing.
 * The real decoders, leg core and caption store run here; only the service on
 * the other end of the binder is played.
 */
class NpuRestartLinesTest {

    private var clockMs = 1_000L

    /** Capture time per side: sound without a break, or the leg would start its stream again. */
    private val capturedAtMs = mutableMapOf(NEAR to 1_000L, FAR to 1_000L)
    private val policy = NpuRetryPolicy { clockMs }.apply {
        beginProbe()
        markReady()
    }
    private val partials = mutableListOf<String>()
    private val store = CaptionStore(
        callKey = "test-call",
        connectElapsedMs = 0L,
        currentGeneration = { 1L },
        onUpdate = { live -> live.partials.values.forEach { partials.add("${it.direction} ${it.text}") } },
    )
    private val source = NpuDecoders(policy)

    /** Answers like NpuCaptionsService: all text so far, the pass count, the stream's epoch. */
    private class PlayedService : NpuSideLink {
        val text = arrayOf("", "")
        val passes = LongArray(2)
        val epochs = IntArray(2)
        val inbox = arrayOf(ArrayDeque<NpuSession.TextMsg>(), ArrayDeque())
        override var opened = true
        override var binderDead = false
        var closed = false
        var error: String? = null
        override fun isClosed() = closed
        override fun enqueueAudio(side: Int, pcm: ByteArray, rateHz: Int) = !binderDead
        override fun enqueueControl(what: Int, side: Int, mode: Int) {
            if (what != NpuProtocol.MSG_RESET_SIDE) return
            text[side] = ""
            if (mode == NpuProtocol.RESET_NEW_STREAM) passes[side] = 0L
            epochs[side]++
        }
        override fun pollText(side: Int) = inbox[side].toList().also { inbox[side].clear() }
        override fun pollError(side: Int): String? = error.also { error = null }
        override fun finishedSeq(side: Int) = 0L
        override fun clearSide(side: Int) = inbox[side].clear()
        fun pass(side: Int, words: String) {
            text[side] += words
            inbox[side].addLast(NpuSession.TextMsg(text[side], ++passes[side], epochs[side]))
        }
    }

    private inner class Run {
        val service = PlayedService()
        val decoders = source.create(service)
        val core = MoonshineBackendCore(
            store, { decoders.getValue(it) }, NemotronTuning.config(), { clockMs },
        ).apply { start() }

        /** One spoken line: sound, a pass with the words, then one without new words ends it. */
        fun line(direction: PcmTapDirection, words: String) {
            val side = if (direction == NEAR) NpuProtocol.SIDE_NEAR else NpuProtocol.SIDE_FAR
            sound(direction)
            service.pass(side, "$words ")
            sound(direction)
            service.pass(side, "")
            sound(direction)
        }

        /** One sentence that grows pass by pass, then a pass without new words. */
        fun growing(direction: PcmTapDirection, pieces: List<String>) {
            val side = if (direction == NEAR) NpuProtocol.SIDE_NEAR else NpuProtocol.SIDE_FAR
            for (piece in pieces + "") {
                sound(direction)
                service.pass(side, piece)
                sound(direction)
            }
        }

        private fun sound(direction: PcmTapDirection) {
            clockMs += CHUNK_MS
            val loud = ShortArray(CHUNK) { if (it % 40 < 20) 8_000 else -8_000 }
            core.pushPcm(PcmChunk("test-call", direction, 1L, 0L, loud, next(direction)))
            while (core.step(direction)) Unit
            decoders.getValue(direction).poll()
        }
    }

    private fun next(direction: PcmTapDirection): Long =
        (capturedAtMs.getValue(direction) + CHUNK_MS).also { capturedAtMs[direction] = it }

    private fun saved(direction: CaptionDirection) =
        store.persistedSegments().filter { it.kind == CaptionKind.FINAL && it.direction == direction }.map { it.text }

    @Test
    fun everyLineAfterARestartAppearsLiveAndInTheTranscript() {
        val near = CaptionDirection.NEAR
        val far = CaptionDirection.FAR
        Run().run {
            for (i in 1..2) line(NEAR, "before near $i")
            for (i in 1..3) line(FAR, "before far $i")
            service.binderDead = true
        }
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.onBinderDeath())
        policy.markReady()

        partials.clear()
        Run().run {
            for (i in 1..4) {
                line(NEAR, "after near $i")
                line(FAR, "after far $i")
            }
        }

        val nearAfter = (1..4).map { "after near $it" }
        val farAfter = (1..4).map { "after far $it" }
        assertEquals((1..2).map { "before near $it" } + nearAfter, saved(near))
        assertEquals((1..3).map { "before far $it" } + farAfter, saved(far))
        assertEquals(nearAfter, partials.filter { it.startsWith("$near ") }.map { it.removePrefix("$near ") }.distinct())
        assertEquals(farAfter, partials.filter { it.startsWith("$far ") }.map { it.removePrefix("$far ") }.distinct())
        val live = store.snapshot().segments.map { it.text }
        assertEquals("on the screen", (nearAfter + farAfter).toSet(), live.filter { it.startsWith("after") }.toSet())
    }

    /** The old decoder thread can outlive the restart when it hangs longer than the wait for it. */
    @Test
    fun aDecoderOfTheEndedProcessCannotTouchTheNewOne() {
        val old = Run().apply { line(NEAR, "before") }
        old.service.binderDead = true
        policy.onBinderDeath()
        old.service.closed = true
        policy.markReady()
        val new = Run().apply { line(NEAR, "after 1") }

        old.service.pass(NpuProtocol.SIDE_NEAR, "late words")
        old.service.error = "late_error"
        old.decoders.getValue(NEAR).poll()

        assertEquals(NpuRetryPolicy.State.READY, policy.state)
        new.line(NEAR, "after 2")
        assertEquals(listOf("before", "after 1", "after 2"), saved(CaptionDirection.NEAR))
    }

    /** AUTO can leave ML Kit for this engine in a call; ML Kit numbers its lines 1, 2, 3. */
    @Test
    fun linesAfterAChangeFromMlKitAppearToo() {
        for (n in 1L..3L) {
            store.onFinal(CaptionKey(1L, NEAR, n, 0, next(NEAR)), "ml kit $n")
        }
        Run().run { for (i in 1..3) line(NEAR, "npu $i") }
        assertEquals(
            listOf("ml kit 1", "ml kit 2", "ml kit 3", "npu 1", "npu 2", "npu 3"),
            saved(CaptionDirection.NEAR),
        )
    }

    /** Seen in a real call: the comma of a line came with the next words and stood in front of them. */
    @Test
    fun aLineNeverStartsWithThePunctuationOfTheOneBefore() {
        Run().run {
            line(NEAR, "welcome his gospel")
            line(NEAR, ", nor is his manner")
            line(NEAR, ".  Three boats")
        }
        assertEquals(
            listOf("welcome his gospel", "nor is his manner", "Three boats"),
            saved(CaptionDirection.NEAR),
        )
    }

    /** S20 call of 28 Dec: the cut fell behind the full stop of the line before; the line stayed open and came again. */
    @Test
    fun aLongLineAfterAFullStopIsCutWithoutRepeatingIt() {
        val words = (1..60).map { "word$it" }
        Run().run {
            line(NEAR, "first line")
            growing(NEAR, listOf(". ") + words.map { "$it " })
            core.requestStop()
            core.finish(NEAR) // the end of the call saves every line still open
        }
        assertEquals(listOf("first", "line") + words, saved(CaptionDirection.NEAR).flatMap { it.split(' ') })
    }

    private companion object {
        const val CHUNK = 1_280
        const val CHUNK_MS = 80L
    }
}
