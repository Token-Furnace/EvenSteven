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
}
