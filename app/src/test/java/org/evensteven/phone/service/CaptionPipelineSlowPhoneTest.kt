package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionPlan
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.SideCaptions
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** #834: what is captioned and what is recorded, per plan. Nothing may be stored that the user did not agree to. */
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
        val far get() = core.leg(PcmTapDirection.FAR)
        fun leg(direction: PcmTapDirection) = core.leg(direction)
        override val id = TranscriptionBackendId.MOONSHINE
        override fun isAvailable() = BackendAvailability(id, true, null)
        override fun start() = core.start()
        override fun stop() = PcmTapDirection.entries.forEach { core.finish(it) }
        override fun pushPcm(chunk: PcmChunk) = core.pushPcm(chunk)
        override fun setDecoding(direction: PcmTapDirection, on: Boolean) = core.setDecoding(direction, on)
    }

    private class Saved : NearAudioWriter {
        val chunks = CopyOnWriteArrayList<Pair<Long, Int>>()
        val rows = CopyOnWriteArrayList<String>()

        @Volatile
        var discarded = false
        override fun append(tMs: Long, samples: ShortArray) {
            chunks += tMs to samples.size
        }
        override fun bind(callRowId: Long) {
            rows += "bind $callRowId"
        }
        override fun commit(callRowId: Long) {
            rows += "commit $callRowId"
        }
        override fun discard() {
            discarded = true
        }
    }

    private val now = AtomicLong(10_000)
    private val opened = CopyOnWriteArrayList<Saved>()
    private var canStore = true
    private val saving = CopyOnWriteArrayList<Boolean>()
    private val savingSides = CopyOnWriteArrayList<CaptionDirection>()
    private val behind = AtomicInteger()
    private val finalized = CopyOnWriteArrayList<ClosedTranscript?>()
    private lateinit var backend: Backend
    private val leg = NearAudioLeg { if (canStore) Saved().also { opened += it } else null }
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
        savedAudio = leg,
        onSaving = { side, isSaving -> savingSides += side; saving += isSaving },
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
    fun aFastPhoneCaptionsBothSidesAndStoresNothing() {
        start(CaptionPlan.of(CaptionSpeed.FAST, SlowPhoneCaptions.MY_SIDE_LATER)).talk()
        assertEquals(PcmTapDirection.entries.toSet(), backend.pushed.toSet())
        assertTrue(opened.isEmpty())
    }

    @Test
    fun nothingIsStoredBeforeTheUserAnswersOrWithTheOtherAnswers() {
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
        assertTrue(opened.isEmpty())
        assertTrue(saving.isEmpty())
    }

    @Test
    fun savingStartsWithTheAnswerAndTheOtherSideStaysLive() {
        val p = start(slow(SlowPhoneCaptions.ASK))
        p.talk()
        val answeredMs = now.get() - 10_000
        p.setPlan(slow(SlowPhoneCaptions.MY_SIDE_LATER))
        waitUntil { saving.toList() == listOf(true) }
        p.talk()
        assertTrue(opened.single().chunks.isNotEmpty())
        assertTrue(opened.single().chunks.all { it.first >= answeredMs })
        assertEquals(setOf(PcmTapDirection.FAR), backend.pushed.toSet())
    }

    @Test
    fun theirSideLaterSavesTheOtherPersonAndKeepsTheOwnSideLive() {
        val p = start(slow(SlowPhoneCaptions.THEIR_SIDE_LATER))
        p.talk()
        waitUntil { saving.toList() == listOf(true) }
        assertEquals(listOf(CaptionDirection.FAR), savingSides.toList())
        assertTrue(opened.single().chunks.isNotEmpty())
        assertEquals(setOf(PcmTapDirection.NEAR), backend.pushed.toSet())
    }

    @Test
    fun mySideOnlyKeepsTheOwnSideLiveAndStoresNothing() {
        start(slow(SlowPhoneCaptions.MY_SIDE_ONLY)).talk()
        assertEquals(setOf(PcmTapDirection.NEAR), backend.pushed.toSet())
        assertTrue(opened.isEmpty())
    }

    @Test
    fun changingTheSavedSideInTheCallDiscardsTheFirstFile() {
        val p = start(slow(SlowPhoneCaptions.MY_SIDE_LATER))
        p.talk()
        p.setPlan(slow(SlowPhoneCaptions.THEIR_SIDE_LATER))
        waitUntil { opened.size == 2 && leg.savingSide() == CaptionDirection.FAR }
        assertTrue(opened[0].discarded)
        assertFalse(opened[1].discarded)
        p.talk()
        assertTrue(opened[1].chunks.isNotEmpty())
        assertEquals(1, opened.count { !it.discarded })
    }

    @Test
    fun mutedOwnSideIsNeverPushedNorSavedWhileTheOtherSideIsSaved() {
        val p = start(slow(SlowPhoneCaptions.THEIR_SIDE_LATER))
        p.talk()
        waitUntil { saving.toList() == listOf(true) }
        val savedBefore = opened.single().chunks.sumOf { it.second }
        assertTrue(savedBefore > 0)
        backend.pushed.clear()
        p.setNearMuted(true)
        p.talk()
        p.talk()
        assertTrue("muted near must not be pushed", backend.pushed.isEmpty())
        assertTrue("far keeps being saved", opened.single().chunks.sumOf { it.second } > savedBefore)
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
    fun ownWordsFromBeforeTheAnswerAreMarkedAsMissing() {
        val p = start(slow(SlowPhoneCaptions.ASK))
        repeat(5) { p.talk() }
        val answeredMs = callMs()
        p.setPlan(slow(SlowPhoneCaptions.MY_SIDE_LATER))
        waitUntil { saving.toList() == listOf(true) }
        p.talk()
        assertGaps(listOf(0L to answeredMs), p.nearGapsAtEnd())
    }

    @Test
    fun ownWordsAreMarkedWhenTheQuestionIsNeverAnswered() {
        val p = start(slow(SlowPhoneCaptions.ASK))
        repeat(5) { p.talk() }
        assertGaps(listOf(0L to callMs()), p.nearGapsAtEnd())
    }

    @Test
    fun ownWordsAreMarkedWhenThereIsNoRoomToSaveThem() {
        canStore = false
        val p = start(slow(SlowPhoneCaptions.MY_SIDE_LATER))
        repeat(5) { p.talk() }
        assertGaps(listOf(0L to callMs()), p.nearGapsAtEnd())
    }

    @Test
    fun savedWordsThatAreDeletedInTheCallAreMarkedOnceTheOwnSideIsWantedAgain() {
        val p = start(slow(SlowPhoneCaptions.MY_SIDE_LATER))
        repeat(5) { p.talk() }
        p.setPlan(slow(SlowPhoneCaptions.OTHER_PERSON_ONLY))
        waitUntil { opened.single().discarded }
        now.addAndGet(5_000)
        p.setPlan(slow(SlowPhoneCaptions.MY_SIDE_LATER))
        waitUntil { opened.size == 2 }
        p.talk()
        assertGaps(listOf(0L to 1_000L), p.nearGapsAtEnd())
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

    /** Audio skipped by the mute is reported before the first saved words. */
    @Test
    fun theMarkKeepsItsTimeWhenAMuteIsReportedFirst() {
        val p = start(slow(SlowPhoneCaptions.ASK))
        repeat(5) { p.talk() }
        p.setNearMuted(true)
        p.setPlan(slow(SlowPhoneCaptions.MY_SIDE_LATER))
        waitUntil { saving.toList() == listOf(true) }
        repeat(25) { p.talk() }
        p.setNearMuted(false)
        p.talk()
        p.talk()
        val gaps = p.nearGapsAtEnd()
        assertGaps(listOf(0L to 1_000L), gaps.take(1))
        assertTrue("$gaps", gaps.size == 2 && gaps[1].first >= 4_000)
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
    fun anOwnSideSavedFromTheStartHasNoSuchMark() {
        val p = start(slow(SlowPhoneCaptions.MY_SIDE_LATER))
        repeat(5) { p.talk() }
        assertGaps(emptyList(), p.nearGapsAtEnd())
    }

    @Test
    fun audioStillWaitingFromBeforeTheAnswerIsNotSaved() {
        val gate = Any()
        val held = NearAudioLeg { synchronized(gate) { Saved().also { opened += it } } }
        val p = CaptionPipeline(
            callKey = "a", connectElapsedMs = 10_000, initialGeneration = 1,
            backendFactory = { context -> listOf(Backend(context.sink).also { backend = it }) },
            nowMs = now::get, drainPollMs = 1,
            initialPlan = slow(SlowPhoneCaptions.ASK), savedAudio = held, onSaving = { side, isSaving -> savingSides += side; saving += isSaving },
        )
        pipeline = p
        // In the ring before the drain threads run and before the answer.
        p.tapStarted("a")
        p.onPcmFrames("a", PcmTapDirection.NEAR, ShortArray(1600) { 900 }, 8000)
        now.addAndGet(500)
        p.setPlan(slow(SlowPhoneCaptions.MY_SIDE_LATER))
        p.start()
        waitUntil { saving.toList() == listOf(true) }
        p.talk()
        assertTrue(opened.single().chunks.isNotEmpty())
        assertTrue(opened.single().chunks.toString(), opened.single().chunks.all { it.first >= 500 })
    }

    @Test
    fun mutedHeldAndCaptionsOffAudioIsNotSaved() {
        val p = start(slow(SlowPhoneCaptions.MY_SIDE_LATER))
        p.talk()
        val saved = opened.single().chunks
        val before = saved.sumOf { it.second }
        assertTrue(before > 0)

        p.setNearMuted(true)
        p.talk()
        p.setNearMuted(false)
        p.setPaused(true)
        p.talk()
        p.setPaused(false)
        p.setCaptionsOn(false)
        p.talk()
        assertEquals(before, saved.sumOf { it.second })
        assertFalse("captions off keeps what was saved before", opened.single().discarded)

        p.setCaptionsOn(true)
        p.talk()
        assertTrue(saved.sumOf { it.second } > before)
        assertEquals(1, opened.size)
    }

    @Test
    fun withCaptionsOffNothingIsOpened() {
        start(slow(SlowPhoneCaptions.MY_SIDE_LATER), captionsOn = false).talk()
        assertTrue(opened.isEmpty())
    }

    @Test
    fun takingTheAnswerBackDeletesTheAudioEvenWhenItIsGivenAgainAtOnce() {
        val p = start(slow(SlowPhoneCaptions.MY_SIDE_LATER))
        p.talk()
        p.setPlan(slow(SlowPhoneCaptions.OTHER_PERSON_ONLY))
        p.setPlan(slow(SlowPhoneCaptions.MY_SIDE_LATER))
        waitUntil { opened.size == 2 }
        assertTrue(opened[0].discarded)
        assertFalse(opened[1].discarded)
        p.setPlan(slow(SlowPhoneCaptions.OTHER_PERSON_ONLY))
        waitUntil { opened[1].discarded }
        waitUntil { saving.last() == false }
    }

    @Test
    fun withoutStorageTheCallGoesOnAndNothingIsPromised() {
        canStore = false
        val p = start(slow(SlowPhoneCaptions.MY_SIDE_LATER))
        p.talk()
        assertEquals(listOf(false), saving.toList())
        assertTrue(PcmTapDirection.FAR in backend.pushed)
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
        savedAudio = leg,
        onSaving = { side, isSaving -> savingSides += side; saving += isSaving },
    ).also { pipeline = it }

    /** Speech is still undecoded when the phone falls behind; [inRing]: not even drained. */
    private fun fallBehind(choice: SlowPhoneCaptions, inRing: Boolean) {
        now.set(10_000)
        opened.clear()
        finalized.clear()
        saving.clear()
        savingSides.clear()
        // The side that goes off with this choice: FAR for THEIR_SIDE_LATER and
        // MY_SIDE_ONLY, NEAR for everything else.
        val offDirection = if (choice == SlowPhoneCaptions.THEIR_SIDE_LATER ||
            choice == SlowPhoneCaptions.MY_SIDE_ONLY
        ) {
            CaptionDirection.FAR
        } else {
            CaptionDirection.NEAR
        }
        val offTap = if (offDirection == CaptionDirection.FAR) PcmTapDirection.FAR else PcmTapDirection.NEAR
        val p = withLegs()
        if (inRing) {
            p.tapStarted("a")
            for (direction in PcmTapDirection.entries) {
                p.onPcmFrames("a", direction, ShortArray(1600) { 9000 }, 8000)
            }
            now.addAndGet(200)
        } else {
            p.start()
            repeat(5) { p.talk() }
        }
        val switchMs = now.get() - 10_000
        p.setPlan(slow(choice))
        p.start()
        waitUntil { !legs.leg(offTap).isDecoding() }
        legs.leg(offTap).step()
        p.talk()
        p.stop()
        assertTrue(p.awaitClosed(5_000))

        val segments = finalized.single()!!.segments
        val found = segments.firstOrNull { it.direction == offDirection }
        val case = "$choice, in ring: $inRing: $found in $segments"
        assertTrue(case, found != null)
        val gap = found!!
        assertEquals(case, CaptionKind.GAP, gap.kind)
        assertEquals(case, 0L, gap.tMs)
        // Nobody answered: what was said after the switch is missing too.
        val lastMs = if (choice == SlowPhoneCaptions.ASK) now.get() - 10_000 else switchMs
        assertTrue(case, gap.endMs in 1..lastMs)
        if (choice.savesAudio) {
            val saved = opened.single().chunks
            assertTrue(case, saved.isNotEmpty() && saved.all { it.first >= gap.endMs })
            assertEquals(case, listOf(offDirection), savingSides.filterIndexed { i, _ -> saving[i] })
        } else {
            assertTrue(case, opened.isEmpty())
        }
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

    @Test
    fun theCallRowTakesTheAudioOverAlsoWhenItComesFirst() {
        leg.bind(7)
        assertTrue(leg.startSaving())
        leg.commit(7)
        assertEquals(listOf("bind 7", "commit 7"), opened.single().rows.toList())
        assertFalse("nothing is opened after the call", leg.startSaving())
        leg.append(1, ShortArray(1))
        assertTrue(opened.single().chunks.isEmpty())
    }

    @Test
    fun aCallWithoutARowLeavesNothing() {
        leg.startSaving()
        leg.discard()
        assertTrue(opened.single().discarded)
        assertFalse(leg.startSaving())
        assertEquals(SideCaptions.SAVE_FOR_LATER, slow(SlowPhoneCaptions.MY_SIDE_LATER).near)
    }
}
