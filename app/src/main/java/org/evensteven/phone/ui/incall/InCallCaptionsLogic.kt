package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.NoCaptionsReason

/**
 * #834 (DESIGN-C 2.4/2.7): pure presentation reducer for the in-call captions
 * region. Kept Android-free so the host JVM tests cover every state rule; the
 * composable in InCallCaptions.kt only renders [CaptionsUiState].
 */
data class CaptionLine(
    /** Stable identity for LazyColumn keys. */
    val id: String,
    /** Speaker the line belongs to; null for a coalesced gap line. */
    val direction: CaptionDirection?,
    /** Segment or partial text; empty for a gap line (the UI renders `[gap]`). */
    val text: String,
    val isPartial: Boolean,
    val isGap: Boolean,
    val tMs: Long,
)

/**
 * Everything the captions region draws. [visible] false means captions are OFF
 * for this call and the composable emits no region and no accessibility node.
 * [locked] is the keyguard mask: it wins over all content and [lines] is then
 * empty so no caption text can reach the UI tree.
 */
data class CaptionsUiState(
    val visible: Boolean,
    val locked: Boolean,
    val paused: Boolean,
    val stale: Boolean,
    val lines: List<CaptionLine>,
    /** No speech engine can run: the region says so instead of staying empty. */
    val unavailable: Boolean = false,
    /** The one side without captions because the phone cannot keep up; both sides: [paused]. */
    val pausedSide: CaptionDirection? = null,
    /** Which sentence [unavailable] shows. */
    val noCaptions: NoCaptionsReason? = null,
)

object InCallCaptionsLogic {

    /** Live window bound (DESIGN-C 1.5); the store already bounds, this is a backstop. */
    const val WINDOW = 100

    /**
     * True when the call has transcript text to make room for. Not when only the
     * one-line "no engine" note shows: then the call screen keeps its normal layout.
     */
    fun hasTranscript(captions: LiveCaptions?): Boolean =
        captions != null &&
            (captions.state != CaptionsState.UNAVAILABLE || captions.segments.isNotEmpty())

    fun reduce(captions: LiveCaptions?, locked: Boolean, noCaptions: NoCaptionsReason? = null): CaptionsUiState {
        if (captions == null && noCaptions != null) {
            return CaptionsUiState(
                visible = true, locked = locked, paused = false, stale = false, lines = emptyList(),
                unavailable = !locked, noCaptions = noCaptions.takeIf { !locked },
            )
        }
        if (captions == null) {
            return CaptionsUiState(visible = false, locked = false, paused = false, stale = false, lines = emptyList())
        }
        if (locked) {
            // Privacy mask: placeholder only, never the content underneath.
            return CaptionsUiState(visible = true, locked = true, paused = false, stale = false, lines = emptyList())
        }
        val live = captions.state == CaptionsState.LIVE
        val allPaused = captions.state == CaptionsState.PAUSED_CANT_KEEP_UP ||
            (live && !captions.decoding)
        val lines = ArrayList<CaptionLine>()
        val window = captions.segments.takeLast(WINDOW)
        for (segment in window) {
            if (segment.kind == CaptionKind.GAP) {
                val last = lines.lastOrNull()
                if (last != null && last.isGap) {
                    // Both directions in the same window coalesce into one
                    // displayed gap line (persisted rows stay per direction).
                    continue
                }
                lines.add(
                    CaptionLine(
                        id = "gap-${segment.seq}",
                        direction = null,
                        text = GAP_TEXT,
                        isPartial = false,
                        isGap = true,
                        tMs = segment.tMs,
                    )
                )
            } else {
                lines.add(
                    CaptionLine(
                        id = "seg-${segment.seq}",
                        direction = segment.direction,
                        text = segment.text,
                        isPartial = false,
                        isGap = false,
                        tMs = segment.tMs,
                    )
                )
            }
        }
        if (live) {
            // At most one partial per direction, NEAR then FAR, after the finals.
            for (direction in listOf(CaptionDirection.NEAR, CaptionDirection.FAR)) {
                val partial = captions.partials[direction] ?: continue
                lines.add(
                    CaptionLine(
                        id = "partial-${direction.name}-${partial.utteranceId}",
                        direction = direction,
                        text = partial.text,
                        isPartial = true,
                        isGap = false,
                        tMs = partial.tMs,
                    )
                )
            }
        }
        return CaptionsUiState(
            visible = true,
            locked = false,
            paused = allPaused,
            stale = !live,
            lines = lines,
            unavailable = captions.state == CaptionsState.UNAVAILABLE,
            pausedSide = if (allPaused || !live) null else captions.pausedSides.singleOrNull(),
            noCaptions = noCaptions,
        )
    }

    /** At the bottom pins. Away from it only the user's own scroll unpins, not text that grew. */
    fun pinAfterScroll(pinned: Boolean, atBottom: Boolean, userScrolls: Boolean): Boolean =
        atBottom || (pinned && !userScrolls)

    /** A new final keeps the pin only when pinned or near the bottom. */
    fun pinAfterNewFinal(pinned: Boolean, withinOneLineOfBottom: Boolean): Boolean =
        pinned || withinOneLineOfBottom

    /** The jump-to-live chip shows exactly while unpinned. */
    fun showJumpToLive(pinned: Boolean): Boolean = !pinned

    /** Auto-scroll only while pinned; never fight backscroll. */
    fun shouldAutoScroll(pinned: Boolean): Boolean = pinned

    /** A gap line carries no text; the UI renders the literal `[gap]` token. */
    private const val GAP_TEXT = ""
}
