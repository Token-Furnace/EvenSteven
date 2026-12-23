package org.evensteven.phone.data

import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.ClosedTranscript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #834 (DESIGN-C 1.5/6.1): caps, gap merge, clamping and re-basing of the
 * persisted transcript. JVM only - the sanitizer is pure :data code.
 *
 * Acceptance-C row mapping: R5 (gap/completeness semantics) -> tests 3 + 4.
 */
class TranscriptSanitizerTest {

    private fun seg(
        seq: Long = 0,
        direction: CaptionDirection = CaptionDirection.NEAR,
        kind: CaptionKind = CaptionKind.FINAL,
        text: String = "",
        tMs: Long = 0,
        endMs: Long = tMs,
    ): CaptionSegment = CaptionSegment(seq, direction, kind, text, tMs, endMs)

    @Test
    fun dropsBlankFinals() {
        val input = listOf(
            seg(seq = 1, kind = CaptionKind.FINAL, text = "   ", tMs = 1),
            seg(seq = 2, kind = CaptionKind.FINAL, text = "keep", tMs = 2),
            seg(seq = 3, direction = CaptionDirection.FAR, kind = CaptionKind.GAP, text = "", tMs = 3, endMs = 5),
        )
        val out = TranscriptSanitizer.sanitize(input)
        assertEquals(2, out.segments.size)
        assertEquals("keep", out.segments[0].text)
        assertEquals(CaptionKind.GAP, out.segments[1].kind)
        assertFalse(out.truncated)
    }

    @Test
    fun forcesGapTextEmpty() {
        val input = listOf(seg(kind = CaptionKind.GAP, text = "should vanish", tMs = 0, endMs = 10))
        val out = TranscriptSanitizer.sanitize(input)
        assertEquals(1, out.segments.size)
        assertEquals("", out.segments[0].text)
        assertEquals(CaptionKind.GAP, out.segments[0].kind)
    }

    @Test
    fun clampsNegativeTMsAndFinalEndMs() {
        val input = listOf(seg(kind = CaptionKind.FINAL, text = "x", tMs = -7, endMs = 100))
        val out = TranscriptSanitizer.sanitize(input)
        assertEquals(1, out.segments.size)
        assertEquals(0L, out.segments[0].tMs)
        assertEquals(0L, out.segments[0].endMs)
    }

    @Test
    fun enforcesPerDirectionMonotonicTMs() {
        val input = listOf(
            seg(seq = 0, direction = CaptionDirection.NEAR, text = "later", tMs = 500),
            // Malformed earlier timestamp for the same direction is clamped up.
            seg(seq = 1, direction = CaptionDirection.NEAR, text = "earlier", tMs = 100),
        )
        val out = TranscriptSanitizer.sanitize(input)
        assertEquals(listOf(500L, 500L), out.segments.map { it.tMs })
    }

    @Test
    fun truncatesSegmentTextTo1024() {
        val longText = "a".repeat(2000)
        val input = listOf(seg(kind = CaptionKind.FINAL, text = longText, tMs = 1))
        val out = TranscriptSanitizer.sanitize(input)
        assertEquals(1, out.segments.size)
        assertEquals(TranscriptSanitizer.MAX_SEGMENT_CHARS, out.segments[0].text.length)
        assertTrue(out.truncated)
    }

    @Test
    fun mergesConsecutiveSameDirectionGapsWithin500Ms() {
        val input = listOf(
            seg(direction = CaptionDirection.NEAR, kind = CaptionKind.GAP, tMs = 0, endMs = 100),
            seg(direction = CaptionDirection.NEAR, kind = CaptionKind.GAP, tMs = 200, endMs = 300),
        )
        val out = TranscriptSanitizer.sanitize(input)
        assertEquals(1, out.segments.size)
        assertEquals(CaptionDirection.NEAR, out.segments[0].direction)
        assertEquals(CaptionKind.GAP, out.segments[0].kind)
        assertEquals(0L, out.segments[0].tMs)
        assertEquals(300L, out.segments[0].endMs)
    }

    @Test
    fun doesNotMergeGapsBeyond500Ms() {
        val input = listOf(
            seg(direction = CaptionDirection.NEAR, kind = CaptionKind.GAP, tMs = 0, endMs = 100),
            seg(direction = CaptionDirection.NEAR, kind = CaptionKind.GAP, tMs = 700, endMs = 800),
        )
        val out = TranscriptSanitizer.sanitize(input)
        assertEquals(2, out.segments.size)
    }

    @Test
    fun neverMergesDifferentDirections() {
        val input = listOf(
            seg(direction = CaptionDirection.NEAR, kind = CaptionKind.GAP, tMs = 0, endMs = 100),
            seg(direction = CaptionDirection.FAR, kind = CaptionKind.GAP, tMs = 50, endMs = 150),
        )
        val out = TranscriptSanitizer.sanitize(input)
        assertEquals(2, out.segments.size)
        assertEquals(CaptionDirection.NEAR, out.segments[0].direction)
        assertEquals(CaptionDirection.FAR, out.segments[1].direction)
    }

    @Test
    fun rebasesSeqsInCaptureOrder() {
        val input = listOf(
            seg(seq = 100, kind = CaptionKind.FINAL, text = "a", tMs = 1),
            seg(seq = 200, direction = CaptionDirection.FAR, kind = CaptionKind.FINAL, text = "b", tMs = 2),
        )
        val out = TranscriptSanitizer.sanitize(input)
        assertEquals(2, out.segments.size)
        assertEquals(0L, out.segments[0].seq)
        assertEquals(1L, out.segments[1].seq)
    }

    @Test
    fun capsSegmentsAt4096KeepingEarliest() {
        val input = (0 until 5000).map { i ->
            seg(
                seq = i.toLong(),
                direction = if (i % 2 == 0) CaptionDirection.NEAR else CaptionDirection.FAR,
                kind = CaptionKind.FINAL,
                text = "x$i",
                tMs = i.toLong(),
            )
        }
        val out = TranscriptSanitizer.sanitize(input)
        assertEquals(4096, out.segments.size)
        assertEquals("x0", out.segments.first().text)
        assertEquals("x4095", out.segments.last().text)
        assertTrue(out.truncated)
    }

    @Test
    fun respectsTotalCharCap() {
        val input = (0 until 300).map { i ->
            seg(seq = i.toLong(), kind = CaptionKind.FINAL, text = "a".repeat(1000), tMs = i.toLong())
        }
        val out = TranscriptSanitizer.sanitize(input)
        val totalChars = out.segments.sumOf { it.text.length }
        assertTrue(totalChars <= TranscriptSanitizer.MAX_TOTAL_CHARS)
        assertTrue(out.segments.size < 300)
        assertTrue(out.truncated)
    }

    @Test
    fun emptyInputIsEmptyAndNotTruncated() {
        val out = TranscriptSanitizer.sanitize(emptyList())
        assertTrue(out.segments.isEmpty())
        assertFalse(out.truncated)
    }

    @Test
    fun ownLinesAddedLaterNeverPushOutSavedOnes() {
        fun line(direction: CaptionDirection, tMs: Long, text: String) =
            CaptionSegment(0, direction, CaptionKind.FINAL, text, tMs)
        val far = List(TranscriptSanitizer.MAX_SEGMENTS - 1) { line(CaptionDirection.FAR, 1000L + it, "f$it") }
        val near = listOf(line(CaptionDirection.NEAR, 5, "second"), line(CaptionDirection.NEAR, 1, "first"))

        val merged = TranscriptSanitizer.mergeNear(ClosedTranscript(far), near)

        assertEquals(listOf("first") + far.map { it.text }, merged.segments.map { it.text })
        assertTrue(merged.meta.truncated)
        assertEquals(TranscriptSanitizer.MAX_SEGMENTS, merged.meta.segmentCount)

        val long = List(256) { line(CaptionDirection.FAR, it.toLong(), "x".repeat(1024)) }
        val full = TranscriptSanitizer.mergeNear(ClosedTranscript(long), near)
        assertEquals(256, full.segments.size)
        assertTrue(full.meta.truncated)
    }

    @Test
    fun writtenUpOtherPersonLinesMergeByTimeIntoOwnLiveOnes() {
        fun line(direction: CaptionDirection, tMs: Long, text: String) =
            CaptionSegment(0, direction, CaptionKind.FINAL, text, tMs)
        val liveNear = ClosedTranscript(
            listOf(line(CaptionDirection.NEAR, 500, "mine1"), line(CaptionDirection.NEAR, 2500, "mine2")),
        )
        val writtenFar = listOf(
            line(CaptionDirection.FAR, 2000, "theirs2"),
            CaptionSegment(0, CaptionDirection.FAR, CaptionKind.GAP, "", 1200, 1800),
            line(CaptionDirection.FAR, 0, "theirs1"),
        )

        val merged = TranscriptSanitizer.mergeNear(liveNear, writtenFar)

        assertEquals(
            listOf(
                CaptionDirection.FAR to 0L,
                CaptionDirection.NEAR to 500L,
                CaptionDirection.FAR to 1200L,
                CaptionDirection.FAR to 2000L,
                CaptionDirection.NEAR to 2500L,
            ),
            merged.segments.map { it.direction to it.tMs },
        )
        assertEquals(1, merged.meta.gapCount)
    }
}
