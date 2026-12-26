package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * #834 foundation: CaptionStore converts keyed engine events into the
 * coordinator-owned live model - replace-by-id partials, seq/utteranceId/tMs
 * assignment, stale-generation and closed-utterance drops (DESIGN-C 1.1,
 * DESIGN-B 9.1 H).
 */
class CaptionStoreTest {

    private fun buildStore(
        generation: AtomicLong = AtomicLong(1L),
        connectElapsedMs: Long = 1000L,
        onUpdate: (LiveCaptions) -> Unit = {},
    ): CaptionStore = CaptionStore(
        callKey = "test-call",
        connectElapsedMs = connectElapsedMs,
        currentGeneration = { generation.get() },
        onUpdate = onUpdate,
    )

    private fun key(
        generation: Long = 1L,
        direction: PcmTapDirection = PcmTapDirection.NEAR,
        utterance: Long = 1L,
        capturedAtMs: Long = 2000L,
        revision: Int = 0,
    ) = CaptionKey(generation, direction, utterance, revision, capturedAtMs)

    @Test
    fun partialReplacesInPlace() {
        val store = buildStore()
        store.onPartial(key(), "hello")
        assertEquals("hello", store.snapshot().partials[CaptionDirection.NEAR]!!.text)
        store.onPartial(key(revision = 1), "hello world")
        val snap = store.snapshot()
        assertEquals(1, snap.partials.size)
        assertEquals("hello world", snap.partials[CaptionDirection.NEAR]!!.text)
    }

    @Test
    fun finalAppendsSegmentClearsPartialAndClosesUtterance() {
        val store = buildStore()
        store.onPartial(key(), "hi")
        store.onFinal(key(), "hello")
        store.onPartial(key(revision = 2), "bye")
        val snap = store.snapshot()
        assertEquals(listOf("hello"), snap.segments.map { it.text })
        assertEquals(CaptionKind.FINAL, snap.segments.single().kind)
        assertTrue(snap.partials.isEmpty())
    }

    @Test
    fun seqStrictlyIncreasesInEmitOrderAcrossDirections() {
        val store = buildStore()
        store.onFinal(key(direction = PcmTapDirection.NEAR, utterance = 1, capturedAtMs = 1100), "near0")
        store.onFinal(key(direction = PcmTapDirection.FAR, utterance = 1, capturedAtMs = 1200), "far0")
        store.onFinal(key(direction = PcmTapDirection.NEAR, utterance = 2, capturedAtMs = 1300), "near1")
        val seqs = store.snapshot().segments.map { it.seq }
        assertEquals(seqs.sorted(), seqs)
        assertEquals(seqs.distinct().size, seqs.size)
    }

    @Test
    fun localUtteranceIdsArePerDirectionAndMonotonic() {
        val store = buildStore()
        store.onPartial(key(direction = PcmTapDirection.NEAR, utterance = -5), "near")
        store.onPartial(key(direction = PcmTapDirection.FAR, utterance = -5), "far")
        val snap = store.snapshot()
        assertEquals(1L, snap.partials[CaptionDirection.NEAR]!!.utteranceId)
        assertEquals(1L, snap.partials[CaptionDirection.FAR]!!.utteranceId)
        // Closing NEAR does not close FAR's local id 1.
        store.onFinal(key(direction = PcmTapDirection.NEAR, utterance = -5), "near final")
        store.onPartial(key(direction = PcmTapDirection.FAR, utterance = -5, revision = 1), "far more")
        assertEquals("far more", store.snapshot().partials[CaptionDirection.FAR]!!.text)
    }

    @Test
    fun staleGenerationIsDropped() {
        val generation = AtomicLong(2L)
        val store = buildStore(generation = generation)
        store.onFinal(key(generation = 1L), "late old-generation final")
        assertTrue(store.snapshot().segments.isEmpty())
        store.onFinal(key(generation = 2L), "current")
        assertEquals(1, store.snapshot().segments.size)
    }

    @Test
    fun lateFinalAfterCallEndIsDropped() {
        val store = buildStore()
        store.onFinal(key(), "before end")
        store.close()
        store.onFinal(key(utterance = 2), "after end")
        store.onGap(key(utterance = 3), "OVERFLOW")
        assertEquals(listOf("before end"), store.snapshot().segments.map { it.text })
    }

    @Test
    fun gapSegmentsCarrySpanAndMergeWithin500Ms() {
        val store = buildStore(connectElapsedMs = 0L)
        store.onGap(key(capturedAtMs = 1000), "OVERFLOW", spanMs = 200)
        store.onGap(key(capturedAtMs = 1700), "PAUSE", spanMs = 100) // within 500 of 1200 end
        store.onGap(key(capturedAtMs = 3000), "MUTE", spanMs = 50) // too far
        val gaps = store.snapshot().segments.filter { it.kind == CaptionKind.GAP }
        assertEquals(2, gaps.size)
        assertEquals(1000L, gaps[0].tMs)
        assertEquals(1800L, gaps[0].endMs)
        assertEquals(3000L, gaps[1].tMs)
    }

    @Test
    fun differentDirectionsNeverMergeGaps() {
        val store = buildStore()
        store.onGap(key(direction = PcmTapDirection.NEAR, capturedAtMs = 1000), "OVERFLOW", spanMs = 100)
        store.onGap(key(direction = PcmTapDirection.FAR, capturedAtMs = 1050), "OVERFLOW", spanMs = 100)
        assertEquals(2, store.snapshot().segments.size)
    }

    @Test
    fun windowKeepsLast100Segments() {
        val store = buildStore()
        repeat(105) { i -> store.onFinal(key(utterance = i.toLong() + 1, capturedAtMs = 1000L + i), "s$i") }
        val segments = store.snapshot().segments
        assertEquals(100, segments.size)
        assertEquals("s5", segments.first().text)
        assertEquals("s104", segments.last().text)
    }

    @Test
    fun oneSidePausedForOverloadLeavesTheOtherSideLive() {
        val updates = mutableListOf<LiveCaptions>()
        val store = buildStore(onUpdate = { updates += it })
        store.onPartial(key(direction = PcmTapDirection.NEAR), "near partial")
        store.onPartial(key(direction = PcmTapDirection.FAR), "far partial")
        store.onKeepUpPause(PcmTapDirection.NEAR, true)
        val snap = updates.last()
        assertEquals(CaptionsState.LIVE, snap.state)
        assertTrue(snap.decoding)
        assertEquals(setOf(CaptionDirection.NEAR), snap.pausedSides)
        assertEquals(setOf(CaptionDirection.FAR), snap.partials.keys)
        store.onKeepUpPause(PcmTapDirection.NEAR, false)
        assertTrue(updates.last().pausedSides.isEmpty())
        assertEquals(4, updates.size)
    }

    @Test
    fun aSidePausedWhileCaptionsAreOffIsStillShownAsPausedAfterwards() {
        val updates = mutableListOf<LiveCaptions>()
        val store = buildStore(onUpdate = { updates += it })
        store.setAccepting(false)
        store.onKeepUpPause(PcmTapDirection.FAR, true)
        assertTrue("nothing is shown while captions are off", updates.isEmpty())
        store.setAccepting(true)
        assertEquals(setOf(CaptionDirection.FAR), updates.single().pausedSides)
        store.onKeepUpPause(PcmTapDirection.NEAR, true)
        assertEquals(false, updates.last().decoding)
    }

    @Test
    fun anOlderSnapshotNeverReplacesANewerOne() {
        val published = java.util.Collections.synchronizedList(mutableListOf<LiveCaptions>())
        val store = buildStore(onUpdate = { published += it })
        val threads = PcmTapDirection.entries.map { side ->
            Thread { repeat(2_000) { store.onKeepUpPause(side, it % 2 == 0) }; store.onKeepUpPause(side, true) }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(published.map { it.version }.sorted(), published.map { it.version })
        assertEquals("the last word is: both paused", 2, published.last().pausedSides.size)
    }

    @Test
    fun pausedStateClearsPartialsAndIsKeptInSnapshots() {
        val store = buildStore()
        store.onPartial(key(), "live partial")
        store.setState(CaptionsState.PAUSED_CANT_KEEP_UP)
        val snap = store.snapshot()
        assertEquals(CaptionsState.PAUSED_CANT_KEEP_UP, snap.state)
        assertTrue(snap.partials.isEmpty())
        store.setState(CaptionsState.LIVE)
        assertTrue(store.snapshot().partials.isEmpty())
    }

    @Test
    fun tMsClampsAtZero() {
        val store = buildStore(connectElapsedMs = 5000L)
        store.onFinal(key(capturedAtMs = 1000L), "before connect")
        assertEquals(0L, store.snapshot().segments.single().tMs)
    }

    @Test
    fun blankFinalIsDropped() {
        val store = buildStore()
        store.onFinal(key(), "   ")
        assertTrue(store.snapshot().segments.isEmpty())
    }

    @Test
    fun onUpdateFiresOnlyForAcceptedChanges() {
        val updates = mutableListOf<LiveCaptions>()
        val store = buildStore(onUpdate = { updates.add(it) })
        store.onFinal(key(), "accepted")
        store.onFinal(key(generation = 99L), "stale")
        store.onFinal(key(), "closed utterance")
        assertEquals(1, updates.size)
    }

    @Test
    fun durableSinkKeepsEverySegmentBeyondTheLiveWindow() {
        val store = buildStore()
        repeat(150) { i ->
            store.onFinal(key(utterance = i.toLong(), capturedAtMs = 1000L + i), "line-$i")
        }
        val persisted = store.persistedSegments()
        // The live window is bounded at 100; the durable sink is not.
        assertEquals(100, store.snapshot().segments.size)
        assertEquals(150, persisted.size)
        assertEquals("line-0", persisted.first().text)
        assertEquals("line-149", persisted.last().text)
        assertEquals(false, store.persistenceOverflowed())
        assertEquals(false, store.isClosed())
    }

    @Test
    fun durableSinkRecordsGapsAndFlagsOverflowAtItsBound() {
        val store = buildStore()
        store.onGap(key(capturedAtMs = 1500L), "overflow", spanMs = 250L)
        assertEquals(1, store.persistedSegments().count { it.kind == CaptionKind.GAP })
        val gap = store.persistedSegments().single()
        assertEquals(CaptionKind.GAP, gap.kind)
        assertEquals(250L, gap.endMs - gap.tMs)

        repeat(4200) { i ->
            store.onFinal(key(utterance = i.toLong(), capturedAtMs = 2000L + i), "x$i")
        }
        assertEquals(4096, store.persistedSegments().size)
        assertTrue(store.persistenceOverflowed())
    }

    // ------------------------------------------------------------------
    // K5: tMs is anchored at CONNECT, not at the ringing prepare()
    // ------------------------------------------------------------------

    @Test
    fun reanchorAtConnectRestartsTheTMsOrigin() {
        // Ringing at T=5000: the pipeline (and store) is created for prepare().
        val store = buildStore(connectElapsedMs = 5000L)
        // Connect at T=10000 (5 s ring), first caption captured 200 ms later.
        store.reanchorConnect(10000L)
        store.onFinal(key(capturedAtMs = 10200L), "hello")
        val segment = store.snapshot().segments.single()
        // Without the re-anchor this would be 5200.
        assertEquals(200L, segment.tMs)
    }

    @Test
    fun beforeReanchorTheCreationInstantIsTheOrigin() {
        val store = buildStore(connectElapsedMs = 5000L)
        store.onFinal(key(capturedAtMs = 5200L), "early")
        assertEquals(200L, store.snapshot().segments.single().tMs)
    }

    // ------------------------------------------------------------------
    // K1: the store is written from many threads (decoder, collector,
    // drain, coordinator) - a hammer that would throw CME or lose seq on
    // the unsynchronized implementation.
    // ------------------------------------------------------------------

    @Test
    fun concurrentHammerNeverThrowsAndNeverLosesSeq() {
        val generation = AtomicLong(1L)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val store = buildStore(generation = generation) { live ->
            try {
                // Every published snapshot is internally consistent.
                val seqs = live.segments.map { it.seq }
                assertTrue("segment seqs must be strictly increasing", seqs.zipWithNext().all { (a, b) -> a < b })
                assertTrue("window bounded", live.segments.size <= 100)
                assertTrue("at most one partial per direction", live.partials.size <= 2)
            } catch (t: Throwable) {
                failures.add(t)
            }
        }
        val threads = 8
        val iterations = 1500
        val start = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
        val futures = (0 until threads).map { t ->
            pool.submit {
                start.await()
                try {
                    for (i in 0 until iterations) {
                        when (t) {
                            0, 1 -> store.onPartial(
                                key(direction = if (t == 0) PcmTapDirection.NEAR else PcmTapDirection.FAR,
                                    utterance = i.toLong(), capturedAtMs = 1000L + i),
                                "p$i",
                            )
                            2, 3 -> store.onFinal(
                                key(direction = if (t == 2) PcmTapDirection.NEAR else PcmTapDirection.FAR,
                                    utterance = 10_000L + t * iterations + i, capturedAtMs = 2000L + i),
                                "f$i",
                            )
                            4 -> store.onGap(key(capturedAtMs = 3000L + i), "overflow", spanMs = 10L)
                            5 -> store.snapshot()
                            6 -> if (i % 2 == 0) store.setState(CaptionsState.LIVE) else store.setState(CaptionsState.PAUSED_CANT_KEEP_UP)
                            else -> {
                                store.snapshot()
                                store.persistedSegments()
                                store.clearPartial(if (i % 2 == 0) CaptionDirection.NEAR else CaptionDirection.FAR)
                            }
                        }
                    }
                } catch (th: Throwable) {
                    failures.add(th)
                }
            }
        }
        start.countDown()
        futures.forEach { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }
        pool.shutdown()
        assertTrue("worker failures: ${failures.map { it.toString() }.take(5)}", failures.isEmpty())

        // Persisted seq is assigned under the lock: strictly increasing, no holes.
        val persisted = store.persistedSegments()
        assertTrue(persisted.isNotEmpty())
        assertEquals(persisted.indices.map { it.toLong() }, persisted.map { it.seq })
        // Every accepted FINAL appears exactly once.
        val finals = persisted.filter { it.kind == CaptionKind.FINAL }
        assertEquals(finals.size, finals.map { it.seq }.distinct().size)
        assertTrue(finals.isNotEmpty())
        // 3000 finals + 1500 gaps exceed the durable bound: truncation is honest.
        assertTrue(store.persistenceOverflowed())
        store.close()
        assertTrue(store.isClosed())
        assertEquals(emptyMap<CaptionDirection, Any>(), store.snapshot().partials)
    }

    // ==================================================================
    // #1041: Open line at hold is saved
    // ==================================================================
    @Test
    fun openLineAtHoldIsSaved() {
        val generation = AtomicLong(2L)
        val store = buildStore(generation = generation)
        // Simulate an open partial that was built up before hold (on the current/old generation).
        store.onPartial(key(generation = 2L), "hello before hold")
        // Mimic the fix: finalize open lines before the generation advances.
        store.finalizeOpenPartials()
        // After finalization, the partial should be gone and a segment should exist.
        val snap = store.snapshot()
        assertTrue("partials must be cleared after finalizeOpenPartials", snap.partials.isEmpty())
        // The text from the open partial should have been saved as a final segment.
        val segments = snap.segments.filter { it.text == "hello before hold" }
        assertTrue("open line text must be saved as a segment", segments.isNotEmpty())
        // It must be a FINAL segment on the right direction, carrying the old generation's tMs.
        assertEquals(1, segments.size)
        assertEquals(CaptionKind.FINAL, segments.single().kind)
        assertEquals(CaptionDirection.NEAR, segments.single().direction)
    }

    // ==================================================================
    // #1041: Queued speech at hold is saved or marked as a gap
    // ==================================================================
    @Test
    fun queuedSpeechAtHoldIsSavedOrMarkedAsGap() {
        val generation = AtomicLong(2L)
        val store = buildStore(generation = generation)
        // Queued speech on both directions, still open (unfinalised) at hold (on the current/old generation).
        store.onPartial(key(generation = 2L, direction = PcmTapDirection.NEAR), "near speech before hold")
        store.onPartial(key(generation = 2L, direction = PcmTapDirection.FAR), "far speech before hold")
        assertEquals(2, store.snapshot().partials.size)
        // At hold, finalize open lines before the generation advances.
        store.finalizeOpenPartials()
        val snap = store.snapshot()
        // No partial lingers after hold - all queued speech is saved or marked.
        assertTrue("no partial lingers after hold", snap.partials.isEmpty())
        // Both sides' speech is saved as final segments (nothing silently lost).
        val texts = snap.segments.map { it.text }.toSet()
        assertTrue("near queued speech saved", texts.contains("near speech before hold"))
        assertTrue("far queued speech saved", texts.contains("far speech before hold"))
        assertEquals(2, snap.segments.size)
        assertTrue(snap.segments.all { it.kind == CaptionKind.FINAL })
    }

    // ==================================================================
    // #1041: Late result from before hold never appears as live line after resume
    // ==================================================================
    @Test
    fun lateResultFromBeforeHoldNeverAppearsAfterResume() {
        val generation = AtomicLong(2L)
        val store = buildStore(generation = generation)
        // A final from the old generation should be dropped.
        store.onFinal(key(generation = 1L), "late old-generation final")
        assertTrue(store.snapshot().segments.isEmpty())
        // A final from the current generation should be accepted.
        store.onFinal(key(generation = 2L), "current")
        assertEquals(1, store.snapshot().segments.size)
        // The store should still be consistent: no stale results lingering.
        assertTrue(store.snapshot().partials.isEmpty())
    }
}
