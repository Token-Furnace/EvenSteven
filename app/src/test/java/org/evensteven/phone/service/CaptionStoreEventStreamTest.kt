package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.remotecontrol.EvenStevenEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * #834 caption event stream: the store emits exactly one event per ACCEPTED
 * mutation and none for dropped ones (stale generation, captions off, closed),
 * so the remote API feed can never show a caption the transcript does not have.
 */
class CaptionStoreEventStreamTest {

    private val events = mutableListOf<EvenStevenEvent.Caption>()
    private val generation = AtomicLong(1L)

    private fun store(connectElapsedMs: Long = 1_000L) = CaptionStore(
        callKey = "call-9",
        connectElapsedMs = connectElapsedMs,
        currentGeneration = { generation.get() },
        onCaptionEvent = { events.add(it) },
    )

    private fun key(
        generation: Long = 1L,
        direction: PcmTapDirection = PcmTapDirection.NEAR,
        utterance: Long = 1L,
        capturedAtMs: Long = 2_000L,
        revision: Int = 0,
    ) = CaptionKey(generation, direction, utterance, revision, capturedAtMs)

    @Test
    fun partial_mirrorsAcceptedMutation() {
        val s = store()
        s.onPartial(key(), "hello")
        val e = events.single()
        assertEquals(EvenStevenEvent.Caption.KIND_PARTIAL, e.kind)
        assertEquals("near", e.side)
        assertEquals(1L, e.utteranceId)
        assertEquals("hello", e.text)
        assertEquals(1_000L, e.startMs) // capturedAtMs - connect anchor
        assertEquals("call-9", e.call)
    }

    @Test
    fun final_carriesEndAndClearsPartial() {
        val s = store()
        s.onPartial(key(), "hel")
        s.onFinal(key(revision = 1), "hello")
        val finals = events.filter { it.kind == EvenStevenEvent.Caption.KIND_FINAL }
        assertEquals(1, finals.size)
        assertEquals("hello", finals.single().text)
        assertEquals(finals.single().startMs, finals.single().endMs)
    }

    @Test
    fun gap_carriesSpanAndCategory() {
        val s = store()
        s.onGap(key(), "OVERFLOW", spanMs = 250)
        val e = events.single()
        assertEquals(EvenStevenEvent.Caption.KIND_GAP, e.kind)
        assertEquals("overflow", e.reason)
        assertEquals(250L, e.droppedMs)
        assertEquals(1, e.gapCount)
        assertEquals(e.startMs!! + 250L, e.endMs)
    }

    @Test
    fun keepUpGap_isAStallNotAPlainGap() {
        val s = store()
        s.onGap(key(), "keep_up")
        val e = events.single()
        assertEquals(EvenStevenEvent.Caption.KIND_ENGINE_STALLED, e.kind)
        assertEquals("keep_up", e.reason)
    }

    @Test
    fun engineErrorGap_isAStall() {
        val s = store()
        s.onGap(key(), "engine_error")
        assertEquals(EvenStevenEvent.Caption.KIND_ENGINE_STALLED, events.single().kind)
    }

    @Test
    fun stalledState_isReported() {
        val s = store()
        s.setState(CaptionsState.PAUSED_CANT_KEEP_UP)
        val e = events.single()
        assertEquals(EvenStevenEvent.Caption.KIND_ENGINE_STALLED, e.kind)
        assertEquals("keep_up", e.reason)
        assertEquals(null, e.side) // engine-wide
    }

    @Test
    fun unavailableState_isReportedWithItsOwnReason() {
        val s = store()
        s.setState(CaptionsState.UNAVAILABLE)
        val e = events.single()
        assertEquals(EvenStevenEvent.Caption.KIND_ENGINE_STALLED, e.kind)
        assertEquals("engine_unavailable", e.reason)
        assertEquals(null, e.side) // engine-wide
    }

    @Test
    fun staleGeneration_emitsNothing() {
        val s = store()
        generation.set(2L)
        s.onPartial(key(generation = 1L), "old")
        s.onFinal(key(generation = 1L), "old")
        s.onGap(key(generation = 1L), "OVERFLOW")
        assertTrue(events.isEmpty())
    }

    @Test
    fun captionsOff_emitsNothingIncludingLateFinals() {
        val s = store()
        s.onPartial(key(), "before")
        events.clear()
        s.setAccepting(false)
        s.onPartial(key(revision = 1), "off")
        s.onFinal(key(utterance = 2), "late")
        s.onGap(key(utterance = 3), "OVERFLOW")
        assertTrue(events.isEmpty())
    }

    @Test
    fun closed_emitsNothing() {
        val s = store()
        s.close()
        s.onFinal(key(), "after close")
        assertTrue(events.isEmpty())
    }

    @Test
    fun blankText_isDroppedWithoutAnEvent() {
        val s = store()
        s.onPartial(key(), "   ")
        s.onFinal(key(), "")
        assertTrue(events.isEmpty())
    }

    @Test
    fun eventOrderMatchesAcceptedOrder() {
        val s = store()
        s.onPartial(key(), "a")
        s.onFinal(key(revision = 1), "ab")
        s.onGap(key(utterance = 2, capturedAtMs = 3_000), "PAUSE", spanMs = 10)
        assertEquals(
            listOf(
                EvenStevenEvent.Caption.KIND_PARTIAL,
                EvenStevenEvent.Caption.KIND_FINAL,
                EvenStevenEvent.Caption.KIND_GAP,
            ),
            events.map { it.kind },
        )
    }
}
