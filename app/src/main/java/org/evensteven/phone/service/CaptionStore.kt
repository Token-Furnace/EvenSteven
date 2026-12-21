package org.evensteven.phone.service

import org.evensteven.phone.data.TranscriptSanitizer
import org.evensteven.phone.model.*
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmTapDirection

/**
 * Coordinator-owned caption state machine: engine events -> UI storage model.
 *
 * Converts keyed caption events ([CaptionKey]) into a windowed segment list and
 * live partials, dropping stale events for outdated call generations and
 * everything after [close].
 *
 * [callKey] is retained in snapshots so downstream can correlate the state with the
 * current call. [currentGeneration] is queried on every event and on [snapshot].
 * [onUpdate] is invoked after each accepted mutation; it is never called for
 * events that were dropped (stale generation or post-close).
 *
 * This is pure Kotlin with no Android imports; it is the binding layer that runs at
 * caption rate, not audio rate.
 */
class CaptionStore(
    private val callKey: String,
    private val connectElapsedMs: Long,
    private val currentGeneration: () -> Long,
    private val onUpdate: (LiveCaptions) -> Unit = {},
) : CaptionSink {

    private var closed = false

    /** Monotonically increasing per-direction utterance id counter. */
    private var nextUtteranceIdByDirection: MutableMap<CaptionDirection, Long> =
        mutableMapOf(CaptionDirection.NEAR to 1, CaptionDirection.FAR to 1)

    /** Live partials: at most one per direction, keyed by local utterance id. */
    private var partials: MutableMap<CaptionDirection, CaptionPartial> = mutableMapOf()

    /** Immutable segments — bounded window of the last 100. */
    private var segments: MutableList<CaptionSegment> = mutableListOf()

    /**
     * #834 durable sink: every accepted FINAL/GAP in capture order, bounded
     * by [TranscriptSanitizer.MAX_SEGMENTS]. Unlike [segments] this list is
     * never trimmed to the UI window; it is what the call log persists. The
     * sanitizer applies the remaining caps at finalize time.
     */
    private var persistedSegments: MutableList<CaptionSegment> = mutableListOf()
    private var persistenceOverflowed: Boolean = false

    /**
     * Tracks which local utterance ids have been finalised (closed) per
     * direction, so later partials/finals for the same utterance are dropped.
     * Local ids are per-direction counters, so the sets must be per direction.
     */
    private var closedUtteranceIds: MutableMap<CaptionDirection, MutableSet<Long>> =
        mutableMapOf(
            CaptionDirection.NEAR to mutableSetOf(),
            CaptionDirection.FAR to mutableSetOf(),
        )

    /** Next global seq counter (strictly increasing in emit order). */
    private var nextSeq: Long = 0

    /** Last tMs for each direction (enforced monotonic at emit time). */
    private var lastTMs: MutableMap<CaptionDirection, Long> =
        mutableMapOf(CaptionDirection.NEAR to 0, CaptionDirection.FAR to 0)

    /** Last GAP segment per direction (for merge logic). */
    private var lastGapInfo: MutableMap<CaptionDirection, CaptionSegment?> =
        mutableMapOf(CaptionDirection.NEAR to null, CaptionDirection.FAR to null)

    /**
     * Maps an engine's opaque utterance id to a local monotonic id.
     * Per direction, each new engineUtteranceId gets the next local id (monotonic
     * from 1). The mapping persists so that later partials for the same utterance
     * resolve to the same local id.
     */
    private val engineToUtteranceId: MutableMap<CaptionDirection, MutableMap<Long, Long>> =
        mutableMapOf()

    init {
        for (dir in CaptionDirection.values()) {
            engineToUtteranceId[dir] = mutableMapOf()
        }
    }

    /**
     * Replace-in-place per (generation, direction, utteranceId).
     */
    override fun onPartial(key: CaptionKey, text: String) {
        if (closed) return
        if (key.callGeneration != currentGeneration()) return
        if (text.isBlank()) return

        val dir = directionFromPcmTap(key.direction)
        val localUtteranceId = ensureUtteranceId(dir, key.engineUtteranceId)
        val tMs = clampTMs(key.capturedAtMs)

        // Enforce per-direction monotonicity of tMs
        val prevTMs = lastTMs[dir] ?: 0L
        if (tMs < prevTMs) return // later text with earlier tMs is malformed

        // Check whether we've already finalised this utterance (a prior final)
        if (closedUtteranceIds.getValue(dir).contains(localUtteranceId)) return

        // Partial replaces in place: same direction, same utteranceId
        partials[dir] = CaptionPartial(
            direction = dir,
            utteranceId = localUtteranceId,
            text = text,
            tMs = tMs,
        )
        lastTMs[dir] = tMs
        emitSnapshot()
    }

    /**
     * Terminal for the utterance; later partials for it are dropped.
     */
    override fun onFinal(key: CaptionKey, text: String) {
        if (closed) return
        if (key.callGeneration != currentGeneration()) return
        if (text.isBlank()) return

        val dir = directionFromPcmTap(key.direction)
        val localUtteranceId = ensureUtteranceId(dir, key.engineUtteranceId)
        val tMs = clampTMs(key.capturedAtMs)

        // Check whether we've already finalised this utterance
        if (closedUtteranceIds.getValue(dir).contains(localUtteranceId)) return

        // Create the final segment
        val seq = nextSeq++
        val segment = CaptionSegment(
            seq = seq,
            direction = dir,
            kind = CaptionKind.FINAL,
            text = text,
            tMs = tMs,
            endMs = tMs,
        )
        trimWindow(segment)
        recordPersisted(segment)

        // Close the local utterance so later partials/finals are dropped
        closedUtteranceIds.getValue(dir).add(localUtteranceId)

        // Clear the live partial for this direction
        partials.remove(dir)

        emitSnapshot()
    }

    /**
     * Category-only discontinuity marker; the UI shows `[gap]`.
     */
    override fun onGap(key: CaptionKey, category: String) {
        onGap(key, category, spanMs = 0L)
    }

    /** Gap with an explicit lost-audio span in ms (seam gaps know their span). */
    fun onGap(key: CaptionKey, category: String, spanMs: Long) {
        if (closed) return
        if (key.callGeneration != currentGeneration()) return

        val dir = directionFromPcmTap(key.direction)
        val tMs = clampTMs(key.capturedAtMs)
        val endMs = tMs + maxOf(0L, spanMs)

        // Enforce per-direction monotonicity of tMs
        val prevTMs = lastTMs[dir] ?: 0L
        if (tMs < prevTMs) return // malformed: later gap with earlier tMs

        val seq = nextSeq++
        val segment = CaptionSegment(
            seq = seq,
            direction = dir,
            kind = CaptionKind.GAP,
            text = GAP_TEXT,
            tMs = tMs,
            endMs = endMs,
        )
        trimWindow(segment)
        recordPersisted(segment)

        lastTMs[dir] = tMs
        lastGapInfo[dir] = segment

        emitSnapshot()
    }

    fun setState(state: CaptionsState) {
        lastState = state
        if (state == CaptionsState.PAUSED_CANT_KEEP_UP) {
            partials.clear()
        }
        emitSnapshot()
    }

    /** Drops one direction's live partial (mute privacy); finals are kept. */
    fun clearPartial(direction: org.evensteven.phone.model.CaptionDirection) {
        if (partials.remove(direction) != null) emitSnapshot()
    }

    fun close() {
        closed = true
        partials.clear()
        emitSnapshot()
    }

    /**
     * #834 durable sink contents for the call log: every accepted segment in
     * capture order (bounded), independent of the 100-line UI window.
     */
    fun persistedSegments(): List<CaptionSegment> = persistedSegments.toList()

    /** True when the durable sink hit its bound and dropped later segments. */
    fun persistenceOverflowed(): Boolean = persistenceOverflowed

    /** Whether [close] already ran (the bounded drain finished). */
    fun isClosed(): Boolean = closed

    /**
     * Returns an immutable snapshot of the current live captions state.
     * The segments list is copied so the caller gets a stable view.
     */
    fun snapshot(): LiveCaptions = LiveCaptions(
        callKey = callKey,
        state = lastState,
        segments = mergedGaps(segments),
        partials = partials.toMap(),
    )

    private var lastState = CaptionsState.LIVE

    // ---- mutators ----------------------------------------------------------

    private fun emitSnapshot() {
        onUpdate(snapshot())
    }

    private fun trimWindow(segment: CaptionSegment) {
        segments.add(segment)
        if (segments.size > 100) {
            segments.removeAt(0)
        }
    }

    /**
     * Appends to the durable sink. Bounded like the UI window but much
     * larger; overflow keeps the earliest segments (the sanitizer's policy)
     * and is reported so the persisted metadata can set `truncated`.
     */
    private fun recordPersisted(segment: CaptionSegment) {
        if (persistedSegments.size >= TranscriptSanitizer.MAX_SEGMENTS) {
            persistenceOverflowed = true
            return
        }
        persistedSegments.add(segment)
    }

    // ---- mapping -----------------------------------------------------------

    /**
     * Maps an engine-owned opaque utterance id to a local monotonic id.
     */
    private fun ensureUtteranceId(dir: CaptionDirection, engineUtteranceId: Long): Long {
        val map = engineToUtteranceId.getValue(dir)
        map[engineUtteranceId]?.let { return it }
        val next = nextUtteranceIdByDirection.getValue(dir)
        nextUtteranceIdByDirection[dir] = next + 1
        map[engineUtteranceId] = next
        return next
    }

    private fun directionFromPcmTap(pcmDir: PcmTapDirection): CaptionDirection =
        when (pcmDir) {
            PcmTapDirection.NEAR -> CaptionDirection.NEAR
            PcmTapDirection.FAR -> CaptionDirection.FAR
        }

    private fun clampTMs(capturedAtMs: Long): Long =
        maxOf(0L, capturedAtMs - connectElapsedMs)

    /**
     * Merge consecutive same-direction GAPs at snapshot time: a GAP whose
     * tMs is within 500 ms of the previous same-direction GAP's endMs is
     * folded into it (endMs extended). Different directions never merge.
     * [CaptionSegment] is immutable, so merged entries REPLACE the list
     * element; the input list is not mutated.
     */
    private fun mergedGaps(input: List<CaptionSegment>): List<CaptionSegment> {
        val out = ArrayList<CaptionSegment>(input.size)
        for (segment in input) {
            val last = out.lastOrNull()
            if (
                segment.kind == CaptionKind.GAP &&
                last != null &&
                last.kind == CaptionKind.GAP &&
                last.direction == segment.direction &&
                segment.tMs <= last.endMs + GAP_MERGE_MS
            ) {
                out[out.size - 1] = last.copy(endMs = maxOf(last.endMs, segment.endMs))
            } else {
                out.add(segment)
            }
        }
        return out
    }

    private companion object {
        /** Consecutive same-direction GAPs closer than this merge (DESIGN-C 1.4). */
        const val GAP_MERGE_MS = 500L

        /** A GAP carries no text; the UI renders the literal `[gap]` token. */
        const val GAP_TEXT = ""
    }
}
