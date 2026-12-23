package org.evensteven.phone.data

import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.ClosedTranscript

/**
 * Sanitized persisted transcript (#834, DESIGN-C 1.5): the segments that may
 * be written to the call log and whether any were dropped by a cap.
 */
data class SanitizedTranscript(
    val segments: List<CaptionSegment>,
    val truncated: Boolean,
)

/**
 * Pure, bounded transcript sanitizer for the persisted call-log rows (#834,
 * DESIGN-C 1.5). Runs on the writer side only; the live UI window is separate.
 *
 * Policy, in order:
 * 1. Drop blank finals (a GAP always carries no text).
 * 2. Clamp `tMs` to >= 0; a FINAL has `endMs == tMs`, a GAP keeps
 *    `endMs >= tMs`.
 * 3. Enforce per-direction monotonic `tMs` by clamping to the last emitted
 *    value (the store already does this; this is the storage-side backstop).
 * 4. Truncate each segment's text to [MAX_SEGMENT_CHARS].
 * 5. Merge consecutive same-direction GAPs whose start is within
 *    [GAP_MERGE_MS] of the previous GAP's end (different directions never
 *    merge).
 * 6. Keep the earliest segments in capture order until [MAX_SEGMENTS] or
 *    [MAX_TOTAL_CHARS] is hit; the rest is dropped and `truncated` is set.
 * 7. Re-base `seq` to 0..n-1 in capture order.
 */
object TranscriptSanitizer {
    const val MAX_SEGMENTS = 4096
    const val MAX_SEGMENT_CHARS = 1024
    const val MAX_TOTAL_CHARS = 262144

    /** Same merge distance the live store uses (DESIGN-C 1.4). */
    const val GAP_MERGE_MS = 500L

    fun sanitize(input: List<CaptionSegment>): SanitizedTranscript {
        val merged = ArrayList<CaptionSegment>(input.size)
        val lastTMs = mutableMapOf<CaptionDirection, Long>()
        var truncated = false

        for (raw in input) {
            if (raw.kind == CaptionKind.FINAL && raw.text.isBlank()) continue

            val tMs = maxOf(0L, raw.tMs)
            val prevTMs = lastTMs[raw.direction]
            val clampedTMs = if (prevTMs != null && tMs < prevTMs) prevTMs else tMs
            val isGap = raw.kind == CaptionKind.GAP
            val text = if (isGap) {
                ""
            } else {
                if (raw.text.length > MAX_SEGMENT_CHARS) truncated = true
                raw.text.take(MAX_SEGMENT_CHARS)
            }
            val endMs = if (isGap) maxOf(clampedTMs, raw.endMs) else clampedTMs

            val segment = raw.copy(
                seq = 0L, // re-based after the caps
                kind = if (isGap) CaptionKind.GAP else CaptionKind.FINAL,
                text = text,
                tMs = clampedTMs,
                endMs = endMs,
            )
            lastTMs[raw.direction] = clampedTMs

            val last = merged.lastOrNull()
            if (isGap && last != null && last.kind == CaptionKind.GAP &&
                last.direction == segment.direction &&
                segment.tMs <= last.endMs + GAP_MERGE_MS
            ) {
                merged[merged.size - 1] = last.copy(endMs = maxOf(last.endMs, segment.endMs))
            } else {
                merged.add(segment)
            }
        }

        val kept = ArrayList<CaptionSegment>(minOf(merged.size, MAX_SEGMENTS))
        var totalChars = 0
        for (segment in merged) {
            if (kept.size >= MAX_SEGMENTS) {
                truncated = true
                break
            }
            val chars = segment.text.length
            if (totalChars + chars > MAX_TOTAL_CHARS) {
                truncated = true
                break
            }
            totalChars += chars
            kept.add(segment.copy(seq = kept.size.toLong()))
        }
        return SanitizedTranscript(segments = kept, truncated = truncated)
    }

    /**
     * Adds the lines written up after the call (#834) to [saved] in time order.
     * The written-up lines carry their own direction - the saved side, NEAR or
     * FAR - so whichever side was live, both end up merged by timestamp. What
     * was already saved is never dropped to make room: [writtenUp] only gets
     * what the caps leave, and `truncated` tells the rest.
     */
    fun mergeNear(saved: ClosedTranscript, writtenUp: List<CaptionSegment>): ClosedTranscript {
        val clean = sanitize(writtenUp.sortedBy { it.tMs })
        var room = MAX_SEGMENTS - saved.segments.size
        var roomChars = MAX_TOTAL_CHARS - saved.segments.sumOf { it.text.length }
        val fitting = clean.segments.takeWhile {
            room -= 1
            roomChars -= it.text.length
            room >= 0 && roomChars >= 0
        }
        // sortedBy is stable: at the same time the saved line stays first.
        val merged = sanitize((saved.segments + fitting).sortedBy { it.tMs })
        return ClosedTranscript(
            segments = merged.segments,
            meta = saved.meta.copy(
                gapCount = merged.segments.count { it.kind == CaptionKind.GAP },
                segmentCount = merged.segments.size,
                truncated = saved.meta.truncated || clean.truncated || merged.truncated ||
                    fitting.size < clean.segments.size,
            ),
        )
    }
}
