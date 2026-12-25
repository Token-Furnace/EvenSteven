package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionPlan
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.service.moonshine.FakeClock
import org.evensteven.phone.service.moonshine.FakeMoonshineDecoder
import org.evensteven.phone.service.moonshine.MoonshineBackendCore
import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionBackendId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** #834: what is captioned, per plan. Nothing may be stored that the user did not agree to. */
class CaptionPipelineSlowPhoneTest {

    private class Backend(val sink: CaptionSink) : Transcriber {
        val pushed = CopyOnWriteArrayList<PcmTapDirection>()
        override val id = TranscriptionBackendId.MOONSHINE
        override fun isAvailable() = BackendAvailability(id, true, null)
        override fun start() {}
        override fun stop() {}
        override fun pushPcm(chunk: PcmChunk) {
            pushed += chunk.direction
        }
    }

    /** The real legs; their decoder threads run only when the test steps them. */
    private class LegBackend(sink: CaptionSink, nowMs: () -> Long) : Transcriber {
        val core = MoonshineBackendCore(sink, { FakeMoonshineDecoder(FakeClock(), it) }, nowMs = nowMs)
        val near get() = core.leg(PcmTapDirection.NEAR)
        override val id = TranscriptionBackendId.MOONSHINE
        override fun isAvailable() = BackendAvailability(id, true, null)
        override fun start() = core.start()
        override fun stop() = PcmTapDirection.entries.forEach { core.finish(it) }
        override fun pushPcm(chunk: PcmChunk) = core.pushPcm(chunk)
        override fun setDecoding(direction: PcmTapDirection, on: Boolean) = core.setDecoding(direction, on)
    }

    private val now = AtomicLong(10_000)
    private val behind = AtomicInteger()
    private val finalized = CopyOnWriteArrayList<ClosedTranscript?>()
    private lateinit var backend: Backend
    private var pipeline: CaptionPipeline? = null

    private fun slow(choice: SlowPhoneCaptions) = CaptionPlan.of(CaptionSpeed.SLOW, choice)

    private fun start(plan: CaptionPlan, captionsOn: Boolean = true) = CaptionPipeline(
        callKey = "a",
        connectElapsedMs = 10_000,
        initialGeneration = 1,
        backendFactory = { context -> listOf(Backend(context.sink).also { backend = it }) },
        nowMs = now::get,
        drainPollMs = 1,
        initialCaptionsOn = captionsOn,
        onFinalized = { finalized += it },
        initialPlan = plan,
        onFallingBehind = { behind.incrementAndGet() },
    ).also {
        pipeline = it
        it.start()
    }

    /** 200 ms of both sides, and waits until the other side came through. */
    private fun CaptionPipeline.talk() {
        val before = queueDrained(PcmTapDirection.NEAR)
        for (direction in PcmTapDirection.entries) onPcmFrames("a", direction, ShortArray(1600) { 900 }, 8000)
        waitUntil { telemetry(PcmTapDirection.NEAR).let { queueDrained(PcmTapDirection.NEAR) >= before } && idle() }
        now.addAndGet(200)
    }

    private fun CaptionPipeline.queueDrained(direction: PcmTapDirection) = telemetry(direction).consumedSamples

    private fun CaptionPipeline.idle() = PcmTapDirection.entries.all { telemetry(it).filledSamples == 0 }.also { Thread.sleep(20) }

    private fun waitUntil(condition: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            assertTrue("not reached in 5 s", System.nanoTime() < end)
            Thread.sleep(2)
        }
    }

    @After
    fun close() {
        pipeline?.stop()
    }

    @Test
    fun aPhoneThatKeepsUpCaptionsBothSides() {
        start(CaptionPlan.of(CaptionSpeed.UNKNOWN, SlowPhoneCaptions.ASK)).talk()
        assertEquals(PcmTapDirection.entries.toSet(), backend.pushed.toSet())
    }

    @Test
    fun nothingIsCaptionedBeforeTheUserAnswersOrWithTheOtherAnswers() {
        val p = start(slow(SlowPhoneCaptions.ASK))
        p.talk()
        for (choice in listOf(SlowPhoneCaptions.OTHER_PERSON_ONLY, SlowPhoneCaptions.ASK)) {
            p.setPlan(slow(choice))
            p.talk()
        }
        assertEquals(setOf(PcmTapDirection.FAR), backend.pushed.toSet())
        backend.pushed.clear()
        p.setPlan(slow(SlowPhoneCaptions.OFF))
        p.talk()
        assertTrue(backend.pushed.isEmpty())
    }

    /** The transcript is null when nothing at all was written in the call. */
    private fun nearGaps() = finalized.single()?.segments.orEmpty()
        .filter { it.kind == CaptionKind.GAP && it.direction == CaptionDirection.NEAR }
        .map { it.tMs to it.endMs }

    /** Stops the call and gives the own gaps; every [talk] is 200 ms of speech. */
    private fun CaptionPipeline.nearGapsAtEnd(): List<Pair<Long, Long>> {
        stop()
        waitUntil { finalized.isNotEmpty() }
        return nearGaps()
    }

    private fun assertGaps(expected: List<Pair<Long, Long>>, actual: List<Pair<Long, Long>>) {
        assertEquals(actual.toString(), expected.size, actual.size)
        for ((e, a) in expected.zip(actual)) {
            assertTrue("$e, was $a", kotlin.math.abs(e.first - a.first) <= 200 && kotlin.math.abs(e.second - a.second) <= 200)
        }
    }

    private fun callMs() = now.get() - 10_000

    @Test
    fun ownWordsAreMarkedWhenTheQuestionIsNeverAnswered() {
        val p = start(slow(SlowPhoneCaptions.ASK))
        repeat(5) { p.talk() }
        assertGaps(listOf(0L to callMs()), p.nearGapsAtEnd())
    }

    @Test
    fun aMuteOrAPauseBeforeTheAnswerIsNotPartOfTheMark() {
        val p = start(slow(SlowPhoneCaptions.ASK))
        repeat(5) { p.talk() }
        p.setNearMuted(true)
        now.addAndGet(60_000)
        p.setNearMuted(false)
        repeat(5) { p.talk() }
        assertGaps(listOf(0L to 1_000L, 61_000L to 62_000L), p.nearGapsAtEnd())
    }

    @Test
    fun switchingCaptionsOffKeepsTheMarkOfWhatWasLostBefore() {
        val p = start(slow(SlowPhoneCaptions.ASK))
        repeat(5) { p.talk() }
        p.setCaptionsOn(false)
        p.talk()
        assertGaps(listOf(0L to 1_000L), p.nearGapsAtEnd())
    }

    @Test
    fun silenceAndAnOwnSideThatIsNotWantedHaveNoMark() {
        val p = start(slow(SlowPhoneCaptions.ASK))
        p.onPcmFrames("a", PcmTapDirection.NEAR, ShortArray(1600), 8000)
        waitUntil { p.idle() }
        p.setPlan(slow(SlowPhoneCaptions.OTHER_PERSON_ONLY))
        repeat(5) { p.talk() }
        assertGaps(emptyList(), p.nearGapsAtEnd())
    }

    @Test
    fun fallingBehindReachesTheCallAndALatePauseOfTheOwnSideIsNotShown() {
        val p = start(CaptionPlan.of(CaptionSpeed.UNKNOWN, SlowPhoneCaptions.ASK))
        backend.sink.onKeepUpPause(PcmTapDirection.NEAR, true)
        assertTrue(p.snapshotCaptions().pausedSides.isNotEmpty())
        backend.sink.onFallingBehind()
        assertEquals(1, behind.get())
        p.setPlan(slow(SlowPhoneCaptions.ASK))
        assertTrue(p.snapshotCaptions().pausedSides.isEmpty())
        backend.sink.onKeepUpPause(PcmTapDirection.NEAR, true)
        assertTrue(p.snapshotCaptions().pausedSides.isEmpty())
    }

    private lateinit var legs: LegBackend

    /** A phone that was fast enough so far, with the real legs; not started. */
    private fun withLegs() = CaptionPipeline(
        callKey = "a",
        connectElapsedMs = 10_000,
        initialGeneration = 1,
        backendFactory = { context -> listOf(LegBackend(context.sink, now::get).also { legs = it }) },
        nowMs = now::get,
        drainPollMs = 1,
        onFinalized = { finalized += it },
        initialPlan = CaptionPlan.of(CaptionSpeed.UNKNOWN, SlowPhoneCaptions.ASK),
    ).also { pipeline = it }

    /** Own speech is still undecoded when the phone falls behind; [inRing]: not even drained. */
    private fun fallBehind(choice: SlowPhoneCaptions, inRing: Boolean) {
        now.set(10_000)
        finalized.clear()
        val p = withLegs()
        if (inRing) {
            p.tapStarted("a")
            p.onPcmFrames("a", PcmTapDirection.NEAR, ShortArray(1600) { 9000 }, 8000)
            now.addAndGet(200)
        } else {
            p.start()
            repeat(5) { p.talk() }
        }
        val switchMs = now.get() - 10_000
        p.setPlan(slow(choice))
        p.start()
        waitUntil { !legs.near.isDecoding() }
        legs.near.step()
        p.talk()
        p.stop()
        assertTrue(p.awaitClosed(5_000))

        val gap = finalized.single()!!.segments.single { it.direction == CaptionDirection.NEAR }
        val case = "$choice, in ring: $inRing: $gap"
        assertEquals(case, CaptionKind.GAP, gap.kind)
        assertEquals(case, 0L, gap.tMs)
        // Nobody answered: what was said after the switch is missing too.
        val lastMs = if (choice == SlowPhoneCaptions.ASK) now.get() - 10_000 else switchMs
        assertTrue(case, gap.endMs in 1..lastMs)
    }

    @Test
    fun fallingBehindMarksTheUndecodedOwnWordsOnceWhateverTheChoice() {
        for (choice in SlowPhoneCaptions.entries) fallBehind(choice, inRing = false)
    }

    @Test
    fun wordsStillInTheRingWhenItFallsBehindAreUnderThatGapToo() {
        for (choice in SlowPhoneCaptions.entries) fallBehind(choice, inRing = true)
    }

    @Test
    fun muteHoldAndCaptionsOffAreNotFallingBehind() {
        val p = withLegs()
        p.start()
        p.setNearMuted(true)
        p.talk()
        p.setNearMuted(false)
        p.setPaused(true)
        p.talk()
        p.setPaused(false)
        p.setCaptionsOn(false)
        p.talk()
        legs.near.step()
        assertTrue(legs.near.isDecoding())
        assertEquals(0L, legs.near.gapsEmitted)
    }
}
