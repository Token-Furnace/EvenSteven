package org.evensteven.phone.service

import org.evensteven.phone.data.TranscriptSanitizer
import org.evensteven.phone.model.*
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.remotecontrol.EvenStevenEvent
import org.evensteven.remotecontrol.EvenStevenEventSanitizer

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
 * [onCaptionEvent] is the caption event stream (#834): exactly one event per
 * ACCEPTED mutation (partial, final, gap, stalled state), in the same order
 * the store accepted them - the single source for the remote API feed. It is
 * invoked while the store lock is held to make that order canonical, so the
 * callback must be fast and must never call back into this store.
 *
 * Threading (K1): every mutator and every read runs under one lock. Events
 * arrive from Moonshine decoder threads, ML Kit collector threads, both
 * caption drain threads (gap listener, close) and the coordinator, so none of
 * the state may be touched unsynchronized. The [onUpdate] callback is invoked
 * OUTSIDE the lock with an immutable snapshot, so a callback that re-enters
 * the store (e.g. reads [snapshot]) can never deadlock.
 *
 * This is pure Kotlin with no Android imports; it is the binding layer that runs at
 * caption rate, not audio rate.
 */
class CaptionStore(
    private val callKey: String,
    connectElapsedMs: Long,
    private val currentGeneration: () -> Long,
    private val onUpdate: (LiveCaptions) -> Unit = {},
    private val onCaptionEvent: (EvenStevenEvent.Caption) -> Unit = {},
) : CaptionSink {

    private val lock = Any()

    /** Orders [onUpdate] calls. Never taken while holding [lock]. */
    private val publishLock = Any()
    private var lastPublishedVersion = 0L
    private var nextVersion = 0L

    /**
     * tMs origin (K5): the pipeline is created at RINGING for prepare(), but
     * the persisted contract is "ms since CONNECT". The coordinator
     * re-anchors this at connect; until then it is the creation instant.
     */
    private var connectAnchorMs: Long = connectElapsedMs

    private var closed = false

    /**
     * #834 K19 off-switch: while false every caption event is dropped at this
     * choke point - no UI update and no durable segment - no matter which
     * backend, drain thread or native path produced it. Re-enabled when the
     * captions switch goes back on (under a new generation). Guarded by [lock].
     */
    private var accepting = true

    /** Last generation whose per-generation utterance maps were initialised. */
    private var eventGeneration: Long? = null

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
     * Re-anchors the tMs origin at call CONNECT (K5). The pipeline is created
     * and prepared at ringing; without this every caption timestamp would
     * carry the ring duration.
     */
    fun reanchorConnect(elapsedMs: Long) {
        synchronized(lock) { connectAnchorMs = elapsedMs }
    }

    /**
     * Call-relative milliseconds for a capture-clock timestamp (same
     * [connectAnchorMs] origin as every segment): the caption event stream and
     * the audio-health detector share one time base with the transcript.
     */
    fun callMs(capturedAtMs: Long): Long = synchronized(lock) { clampTMs(capturedAtMs) }

    /**
     * Replace-in-place per (generation, direction, utteranceId).
     */
    override fun onPartial(key: CaptionKey, text: String) = mutate {
        if (closed || !accepting) return@mutate null
        if (key.callGeneration != currentGeneration()) return@mutate null
        enterGenerationLocked(key.callGeneration)
        if (text.isBlank()) return@mutate null

        val dir = directionFromPcmTap(key.direction)
        val localUtteranceId = ensureUtteranceId(dir, key.engineUtteranceId)
        val tMs = clampTMs(key.capturedAtMs)

        // Enforce per-direction monotonicity of tMs
        val prevTMs = lastTMs[dir] ?: 0L
        if (tMs < prevTMs) return@mutate null // later text with earlier tMs is malformed

        // Check whether we've already finalised this utterance (a prior final)
        if (closedUtteranceIds.getValue(dir).contains(localUtteranceId)) return@mutate null

        // Partial replaces in place: same direction, same utteranceId
        partials[dir] = CaptionPartial(
            direction = dir,
            utteranceId = localUtteranceId,
            text = text,
            tMs = tMs,
        )
        lastTMs[dir] = tMs
        emitCaptionLocked(
            captionEvent(
                kind = EvenStevenEvent.Caption.KIND_PARTIAL,
                direction = dir,
                utteranceId = localUtteranceId,
                text = text,
                startMs = tMs,
            ),
        )
        snapshotLocked()
    }

    /**
     * Terminal for the utterance; later partials for it are dropped.
     */
    override fun onFinal(key: CaptionKey, text: String) = mutate {
        if (closed || !accepting) return@mutate null
        if (key.callGeneration != currentGeneration()) return@mutate null
        enterGenerationLocked(key.callGeneration)
        if (text.isBlank()) return@mutate null

        val dir = directionFromPcmTap(key.direction)
        val localUtteranceId = ensureUtteranceId(dir, key.engineUtteranceId)
        val tMs = clampTMs(key.capturedAtMs)

        // Check whether we've already finalised this utterance
        if (closedUtteranceIds.getValue(dir).contains(localUtteranceId)) return@mutate null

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

        emitCaptionLocked(
            captionEvent(
                kind = EvenStevenEvent.Caption.KIND_FINAL,
                direction = dir,
                utteranceId = localUtteranceId,
                text = text,
                startMs = tMs,
                endMs = segment.endMs,
            ),
        )
        snapshotLocked()
    }

    /**
     * Category-only discontinuity marker; the UI shows `[gap]`.
     */
    override fun onGap(key: CaptionKey, category: String) {
        onGap(key, category, spanMs = 0L)
    }

    /** Gap with an explicit lost-audio span in ms (seam gaps know their span). */
    override fun onGap(key: CaptionKey, category: String, spanMs: Long) = addGap(key, category, spanMs, late = false)

    /**
     * A gap that is known only later, such as own words that turn out not to be
     * saved. It keeps its true time and goes in before what came after it.
     */
    fun onLateGap(key: CaptionKey, category: String, spanMs: Long) = addGap(key, category, spanMs, late = true)

    private fun addGap(key: CaptionKey, category: String, spanMs: Long, late: Boolean) = mutate {
        if (closed || !accepting) return@mutate null
        if (key.callGeneration != currentGeneration()) return@mutate null
        enterGenerationLocked(key.callGeneration)

        val dir = directionFromPcmTap(key.direction)
        // Per-direction monotonicity of tMs by clamping, never by dropping: a
        // seam gap carries live time, so the gap of a decoder that is seconds
        // behind comes later with an earlier time, and it is still lost audio.
        val capturedTMs = clampTMs(key.capturedAtMs)
        val tMs = if (late) capturedTMs else maxOf(capturedTMs, lastTMs[dir] ?: 0L)
        val endMs = maxOf(tMs, capturedTMs + maxOf(0L, spanMs))

        val seq = nextSeq++
        val segment = CaptionSegment(
            seq = seq,
            direction = dir,
            kind = CaptionKind.GAP,
            text = GAP_TEXT,
            tMs = tMs,
            endMs = endMs,
        )
        trimWindow(segment, late)
        recordPersisted(segment, late)

        lastTMs[dir] = maxOf(tMs, lastTMs[dir] ?: 0L)
        if (!late) lastGapInfo[dir] = segment

        // #834: the same accepted gap is one engine-health event. keep_up /
        // engine_error are decoder stalls; seam gaps (overflow/pause/mute) are
        // audio loss with a known dropped span.
        val categoryToken = category.lowercase()
        val stalled = categoryToken == REASON_KEEP_UP || categoryToken == REASON_ENGINE_ERROR
        emitCaptionLocked(
            captionEvent(
                kind = if (stalled) {
                    EvenStevenEvent.Caption.KIND_ENGINE_STALLED
                } else {
                    EvenStevenEvent.Caption.KIND_GAP
                },
                direction = dir,
                startMs = tMs,
                endMs = endMs,
                reason = categoryToken,
                droppedMs = maxOf(0L, spanMs),
                gapCount = 1,
            ),
        )
        snapshotLocked()
    }

    fun setState(state: CaptionsState) = mutate {
        lastState = state
        if (state != CaptionsState.LIVE) {
            partials.clear()
            // Decoder pause / no engine are engine-health facts on the same stream.
            emitCaptionLocked(
                captionEvent(
                    kind = EvenStevenEvent.Caption.KIND_ENGINE_STALLED,
                    direction = null,
                    reason = when (state) {
                        CaptionsState.UNAVAILABLE -> REASON_ENGINE_UNAVAILABLE
                        else -> REASON_KEEP_UP
                    },
                ),
            )
        }
        snapshotLocked()
    }

    /**
     * One side paused or resumed. Kept while captions are switched off too: the
     * decoder is still paused when they come back on. No stream event here: the
     * decoder's keep_up gap already is the engine_stalled event of that side.
     */
    override fun onKeepUpPause(direction: PcmTapDirection, paused: Boolean) = mutate {
        if (closed) return@mutate null
        val dir = directionFromPcmTap(direction)
        val changed = if (paused) pausedSides.add(dir) else pausedSides.remove(dir)
        if (paused) partials.remove(dir)
        if (changed && accepting) snapshotLocked() else null
    }

    /** Drops one direction's live partial (mute privacy); finals are kept. */
    fun clearPartial(direction: org.evensteven.phone.model.CaptionDirection) = mutate {
        if (partials.remove(direction) != null) snapshotLocked() else null
    }

    /**
     * #834 K19: the captions off-switch. While false every caption event
     * (partial/final/gap) is dropped before it can reach the UI or the durable
     * sink, whichever backend or thread produced it; live partials are cleared
     * so no stale line survives. [close] and [setState] keep working - call
     * teardown must never depend on the switch.
     */
    fun setAccepting(value: Boolean) = mutate {
        val back = value && !accepting
        accepting = value
        if (!value) partials.clear()
        // A paused side may never send another event: show its notice again now.
        if (back && !closed && pausedSides.isNotEmpty()) snapshotLocked() else null
    }

    fun close() = mutate {
        closed = true
        partials.clear()
        snapshotLocked()
    }

    /**
     * #1041: Finalize any open caption lines before a generation change,
     * so words spoken just before hold are saved to the transcript.
     * Must be called before [setGeneration] advances the generation,
     * so that [onFinal]'s generation acceptance check passes (the key's
     * callGeneration still equals the current generation at this point).
     * After this runs, the generation may advance and any results carrying
     * the old generation will be dropped by the stale-drop gate.
     */
    fun finalizeOpenPartials() = mutate {
        for (dir in CaptionDirection.values()) {
            partials[dir]?.let { partial ->
                // Find the engine utterance id that maps to this partial's
                // local monotonic id, so ensureUtteranceId resolves to the
                // same local id and closedUtteranceIds tracking stays correct.
                val engineUtteranceId = engineToUtteranceId.getValue(dir).entries
                    .firstOrNull { it.value == partial.utteranceId }?.key
                    ?: 0L
                val key = CaptionKey(
                    callGeneration = currentGeneration(),
                    direction = pcmTapDirection(dir),
                    engineUtteranceId = engineUtteranceId,
                    revision = 0,
                    capturedAtMs = partial.tMs,
                )
                onFinal(key, partial.text)
            }
        }
        snapshotLocked()
    }

    /**
     * #834 durable sink contents for the call log: every accepted segment in
     * capture order (bounded), independent of the 100-line UI window.
     */
    fun persistedSegments(): List<CaptionSegment> = synchronized(lock) { persistedSegments.toList() }

    /** True when the durable sink hit its bound and dropped later segments. */
    fun persistenceOverflowed(): Boolean = synchronized(lock) { persistenceOverflowed }

    /** Whether [close] already ran (the bounded drain finished). */
    fun isClosed(): Boolean = synchronized(lock) { closed }

    /**
     * Returns an immutable snapshot of the current live captions state.
     * The segments list is copied so the caller gets a stable view.
     */
    fun snapshot(): LiveCaptions = synchronized(lock) { snapshotLocked() }

    private var lastState = CaptionsState.LIVE

    /** Sides whose decoder is paused for overload. Guarded by [lock]. */
    private val pausedSides = mutableSetOf<CaptionDirection>()

    // ---- mutators ----------------------------------------------------------

    /**
     * Runs [block] under the store lock; when it returns a snapshot the
     * callback fires OUTSIDE the lock (K1: re-entrant callbacks are safe).
     */
    private inline fun mutate(block: () -> LiveCaptions?) {
        val snapshot = synchronized(lock) { block() } ?: return
        // Two decoder threads can get here in the wrong order; an older snapshot
        // must not undo a pause notice, since no later event may correct it.
        synchronized(publishLock) {
            if (snapshot.version <= lastPublishedVersion) return
            lastPublishedVersion = snapshot.version
            onUpdate(snapshot)
        }
    }

    // ---- event stream ------------------------------------------------------

    /**
     * Builds one caption event from an accepted store mutation. [call] is the
     * opaque call key in bounded token form; [engine] is filled by the
     * pipeline (the store has no backend binding).
     */
    private fun captionEvent(
        kind: String,
        direction: CaptionDirection?,
        utteranceId: Long? = null,
        text: String? = null,
        startMs: Long? = null,
        endMs: Long? = null,
        reason: String? = null,
        droppedMs: Long? = null,
        gapCount: Int? = null,
    ): EvenStevenEvent.Caption = EvenStevenEvent.Caption(
        tMono = 0L,
        tWall = 0L,
        screen = SCREEN,
        call = EvenStevenEventSanitizer.sanitizeCallId(callKey),
        kind = kind,
        side = when (direction) {
            CaptionDirection.NEAR -> EvenStevenEvent.Caption.SIDE_NEAR
            CaptionDirection.FAR -> EvenStevenEvent.Caption.SIDE_FAR
            null -> null
        },
        utteranceId = utteranceId,
        text = text,
        startMs = startMs,
        endMs = endMs,
        reason = reason,
        droppedMs = droppedMs,
        gapCount = gapCount,
    )

    /** Runs the event callback under the lock: canonical order, no re-entry. */
    private fun emitCaptionLocked(event: EvenStevenEvent.Caption) {
        onCaptionEvent(event)
    }

    private fun snapshotLocked(): LiveCaptions = LiveCaptions(
        callKey = callKey,
        state = lastState,
        segments = mergedGaps(segments),
        partials = partials.toMap(),
        pausedSides = pausedSides.toSet(),
        version = ++nextVersion,
    )

    private fun trimWindow(segment: CaptionSegment, late: Boolean = false) {
        segments.addInTime(segment, late)
        if (segments.size > 100) {
            segments.removeAt(0)
        }
    }

    private fun MutableList<CaptionSegment>.addInTime(segment: CaptionSegment, late: Boolean) {
        val at = if (late) indexOfFirst { it.tMs > segment.tMs } else -1
        if (at < 0) add(segment) else add(at, segment)
    }

    /**
     * Appends to the durable sink. Bounded like the UI window but much
     * larger; overflow keeps the earliest segments (the sanitizer's policy)
     * and is reported so the persisted metadata can set `truncated`.
     */
    private fun recordPersisted(segment: CaptionSegment, late: Boolean = false) {
        if (persistedSegments.size >= TranscriptSanitizer.MAX_SEGMENTS) {
            persistenceOverflowed = true
            return
        }
        persistedSegments.addInTime(segment, late)
    }

    // ---- mapping -----------------------------------------------------------

    /**
     * A new call generation (re-enable after off, hold boundary, rebind) must
     * not reuse old local utterance ids or keep old engineUtteranceId ->
     * closed-id mappings. nextUtteranceIdByDirection and nextSeq stay
     * monotonic for the whole call; old-generation events are rejected by the
     * caller's currentGeneration() check before this runs.
     */
    private fun enterGenerationLocked(callGeneration: Long) {
        if (eventGeneration == callGeneration) return
        eventGeneration = callGeneration
        for (dir in CaptionDirection.values()) {
            engineToUtteranceId.getValue(dir).clear()
            closedUtteranceIds.getValue(dir).clear()
            partials.remove(dir)
            lastTMs[dir] = 0L
            lastGapInfo[dir] = null
        }
    }

    /**
     * Maps an engine-owned opaque utterance id to a local monotonic id.
     */
    private fun ensureUtteranceId(dir: CaptionDirection, engineUtteranceId: Long): Long {        val map = engineToUtteranceId.getValue(dir)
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

    /** Reverse of [directionFromPcmTap]: storage direction back to the engine-facing tap direction. */
    private fun pcmTapDirection(dir: CaptionDirection): PcmTapDirection =
        when (dir) {
            CaptionDirection.NEAR -> PcmTapDirection.NEAR
            CaptionDirection.FAR -> PcmTapDirection.FAR
        }

    private fun clampTMs(capturedAtMs: Long): Long =
        maxOf(0L, capturedAtMs - connectAnchorMs)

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

        /** Emitting surface for caption stream events. */
        const val SCREEN = "incall"

        /** Decoder keep-up pause category (LegDecoderCore / CaptionPipeline). */
        const val REASON_KEEP_UP = "keep_up"

        /** Decoder error category (Moonshine Error -> emitGap("engine_error")). */
        const val REASON_ENGINE_ERROR = "engine_error"

        /** No captions engine could be started (AUTO exhausted / manual unavailable). */
        const val REASON_ENGINE_UNAVAILABLE = "engine_unavailable"
    }
}
