package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.*
import org.evensteven.phone.model.CaptionDirection.FAR
import org.evensteven.phone.model.CaptionDirection.NEAR
import org.junit.Assert.*
import org.junit.Test

/**
 * Host JUnit for the pure in-call captions UI reducer (#834, DESIGN-C 2.7).
 *
 * Scope: [InCallCaptionsLogic] only. The store already owns partial
 * replacement/clearing, so a partial is "one per direction" in the published
 * [LiveCaptions] snapshot and each one simply becomes one line here.
 */
class InCallCaptionsLogicTest {

    // ------------------------------------------------------------------ OFF

    @Test
    fun `null captions is OFF and renders nothing`() {
        val ui = InCallCaptionsLogic.reduce(captions = null, locked = false)

        assertFalse(ui.visible)
        assertFalse(ui.locked)
        assertTrue(ui.lines.isEmpty())
    }

    @Test
    fun `null captions stays OFF even while locked`() {
        // OFF means the whole captions region is absent, so there is nothing to mask.
        val ui = InCallCaptionsLogic.reduce(captions = null, locked = true)

        assertFalse(ui.visible)
        assertFalse(ui.locked)
        assertTrue(ui.lines.isEmpty())
    }

    // ---------------------------------------------------------- UNAVAILABLE

    @Test
    fun `no engine is said as unavailable, not as paused`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(state = CaptionsState.UNAVAILABLE),
            locked = false,
        )

        assertTrue(ui.visible)
        assertTrue(ui.unavailable)
        assertFalse(ui.paused)
        assertTrue(ui.stale)
    }

    // ----------------------------------------------------------------- LIVE

    @Test
    fun `empty live captions are visible with no lines`() {
        val ui = InCallCaptionsLogic.reduce(snapshot(), locked = false)

        assertTrue(ui.visible)
        assertFalse(ui.locked)
        assertFalse(ui.paused)
        assertFalse(ui.stale)
        assertTrue(ui.lines.isEmpty())
    }

    @Test
    fun `live finals become one line each in list order`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(segments = listOf(final(7, NEAR, "hello"), final(8, FAR, "world"))),
            locked = false,
        )

        assertTrue(ui.visible)
        assertFalse(ui.paused)
        assertFalse(ui.stale)
        assertEquals(2, ui.lines.size)
        assertLine(ui.lines[0], id = "seg-7", direction = NEAR, text = "hello", tMs = 7)
        assertLine(ui.lines[1], id = "seg-8", direction = FAR, text = "world", tMs = 8)
    }

    @Test
    fun `single gap renders as a gap line without a direction`() {
        val ui = InCallCaptionsLogic.reduce(snapshot(segments = listOf(gap(4, FAR))), locked = false)

        assertEquals(1, ui.lines.size)
        assertLine(ui.lines[0], id = "gap-4", direction = null, text = "", isGap = true, tMs = 4)
    }

    @Test
    fun `consecutive gaps coalesce across directions and keep the first id`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(segments = listOf(gap(3, NEAR), gap(4, FAR), gap(5, NEAR))),
            locked = false,
        )

        assertEquals(1, ui.lines.size)
        assertLine(ui.lines[0], id = "gap-3", direction = null, text = "", isGap = true)
    }

    @Test
    fun `a final breaks a gap run`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(segments = listOf(gap(0, NEAR), final(1, NEAR), gap(2, FAR), gap(3, NEAR))),
            locked = false,
        )

        assertEquals(listOf("gap-0", "seg-1", "gap-2"), ui.lines.map { it.id })
    }

    // ------------------------------------------------------------- PARTIALS

    @Test
    fun `partials come after finals, NEAR before FAR regardless of map order`() {
        val partials = mapOf(
            // Deliberately inserted FAR first: display order is fixed, not map order.
            FAR to partial(FAR, utteranceId = 22, text = "far partial"),
            NEAR to partial(NEAR, utteranceId = 11, text = "near partial"),
        )
        val ui = InCallCaptionsLogic.reduce(
            snapshot(segments = listOf(final(0)), partials = partials),
            locked = false,
        )

        assertEquals(listOf("seg-0", "partial-NEAR-11", "partial-FAR-22"), ui.lines.map { it.id })
        assertLine(
            ui.lines[1],
            id = "partial-NEAR-11",
            direction = NEAR,
            text = "near partial",
            isPartial = true,
            tMs = 50,
        )
        assertLine(
            ui.lines[2],
            id = "partial-FAR-22",
            direction = FAR,
            text = "far partial",
            isPartial = true,
            tMs = 50,
        )
    }

    @Test
    fun `one partial line per direction`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(
                partials = mapOf(
                    FAR to partial(FAR, utteranceId = 2),
                    NEAR to partial(NEAR, utteranceId = 1),
                ),
            ),
            locked = false,
        )

        assertEquals(2, ui.lines.size)
        assertTrue(ui.lines.all { it.isPartial })
        assertEquals(listOf(NEAR, FAR), ui.lines.map { it.direction })
    }

    @Test
    fun `partial without finals is still a line`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(partials = mapOf(NEAR to partial(NEAR, utteranceId = 5, text = "hi"))),
            locked = false,
        )

        assertEquals(1, ui.lines.size)
        assertLine(ui.lines[0], id = "partial-NEAR-5", direction = NEAR, text = "hi", isPartial = true)
    }

    // --------------------------------------------------------------- PAUSED

    @Test
    fun `paused keeps finals and gap lines but clears partials`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(
                state = CaptionsState.PAUSED_CANT_KEEP_UP,
                segments = listOf(final(0, NEAR, "a"), gap(1, FAR), final(2, FAR, "b")),
                // Defensive: even if a stale partial is still in the snapshot, PAUSED hides it.
                partials = mapOf(
                    NEAR to partial(NEAR, utteranceId = 1),
                    FAR to partial(FAR, utteranceId = 2),
                ),
            ),
            locked = false,
        )

        assertTrue(ui.visible)
        assertFalse(ui.locked)
        assertTrue(ui.paused)
        assertTrue(ui.stale)
        assertEquals(listOf("seg-0", "gap-1", "seg-2"), ui.lines.map { it.id })
        assertTrue(ui.lines.none { it.isPartial })
    }

    @Test
    fun `one paused side is named and the other side stays live`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(partials = mapOf(FAR to partial(FAR)), pausedSides = setOf(NEAR)),
            locked = false,
        )

        assertEquals(NEAR, ui.pausedSide)
        assertFalse(ui.paused)
        assertFalse(ui.stale)
        assertEquals(1, ui.lines.size)
    }

    @Test
    fun `both sides paused show the general message only`() {
        val ui = InCallCaptionsLogic.reduce(snapshot(pausedSides = setOf(NEAR, FAR)), locked = false)

        assertTrue(ui.paused)
        assertEquals(null, ui.pausedSide)
    }

    @Test
    fun `a paused side is not shown on the lock screen`() {
        val ui = InCallCaptionsLogic.reduce(snapshot(pausedSides = setOf(NEAR)), locked = true)

        assertTrue(ui.locked)
        assertEquals(null, ui.pausedSide)
    }

    @Test
    fun `paused with no segments is still visible and stale`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(state = CaptionsState.PAUSED_CANT_KEEP_UP),
            locked = false,
        )

        assertTrue(ui.visible)
        assertTrue(ui.paused)
        assertTrue(ui.stale)
        assertTrue(ui.lines.isEmpty())
    }

    // --------------------------------------------------------------- LOCKED

    @Test
    fun `locked masks live content`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(
                segments = listOf(final(0), gap(1)),
                partials = mapOf(NEAR to partial(NEAR)),
            ),
            locked = true,
        )

        assertTrue(ui.visible)
        assertTrue(ui.locked)
        assertTrue(ui.lines.isEmpty())
    }

    @Test
    fun `locked masks paused content`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(
                state = CaptionsState.PAUSED_CANT_KEEP_UP,
                segments = listOf(final(0), gap(1)),
                partials = mapOf(FAR to partial(FAR)),
            ),
            locked = true,
        )

        assertTrue(ui.visible)
        assertTrue(ui.locked)
        assertTrue(ui.lines.isEmpty())
    }

    // --------------------------------------------------------------- WINDOW

    @Test
    fun `window is one hundred segments`() {
        assertEquals(100, InCallCaptionsLogic.WINDOW)
    }

    @Test
    fun `window keeps only the last hundred segments`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(segments = (0L until 150L).map { final(it) }),
            locked = false,
        )

        assertEquals(InCallCaptionsLogic.WINDOW, ui.lines.size)
        assertEquals("seg-50", ui.lines.first().id)
        assertEquals("seg-149", ui.lines.last().id)
    }

    @Test
    fun `exactly the window size renders every segment`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(segments = (0L until 100L).map { final(it) }),
            locked = false,
        )

        assertEquals(100, ui.lines.size)
        assertEquals("seg-0", ui.lines.first().id)
        assertEquals("seg-99", ui.lines.last().id)
    }

    @Test
    fun `window drops exactly the oldest segment at one hundred and one`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(segments = (0L..100L).map { final(it) }),
            locked = false,
        )

        assertEquals(100, ui.lines.size)
        assertEquals("seg-1", ui.lines.first().id)
        assertEquals("seg-100", ui.lines.last().id)
    }

    @Test
    fun `partials are not counted against the segment window`() {
        val ui = InCallCaptionsLogic.reduce(
            snapshot(
                segments = (0L until 100L).map { final(it) },
                partials = mapOf(
                    NEAR to partial(NEAR, utteranceId = 1),
                    FAR to partial(FAR, utteranceId = 2),
                ),
            ),
            locked = false,
        )

        assertEquals(102, ui.lines.size)
        assertEquals("partial-NEAR-1", ui.lines[100].id)
        assertEquals("partial-FAR-2", ui.lines[101].id)
    }

    // -------------------------------------------------------------- PINNING

    @Test
    fun `only the user's own scroll away from the bottom stops following`() {
        for (user in listOf(true, false)) {
            assertTrue(InCallCaptionsLogic.pinAfterScroll(pinned = true, atBottom = true, userScrolls = user))
            assertTrue(InCallCaptionsLogic.pinAfterScroll(pinned = false, atBottom = true, userScrolls = user))
            assertFalse(InCallCaptionsLogic.pinAfterScroll(pinned = false, atBottom = false, userScrolls = user))
        }
        assertFalse(InCallCaptionsLogic.pinAfterScroll(pinned = true, atBottom = false, userScrolls = true))
        assertTrue("text grew", InCallCaptionsLogic.pinAfterScroll(pinned = true, atBottom = false, userScrolls = false))
    }

    @Test
    fun `pinAfterNewFinal keeps a pin, re-pins near the bottom, else stays unpinned`() {
        assertTrue("stays pinned", InCallCaptionsLogic.pinAfterNewFinal(pinned = true, withinOneLineOfBottom = false))
        assertTrue("stays pinned at bottom", InCallCaptionsLogic.pinAfterNewFinal(pinned = true, withinOneLineOfBottom = true))
        assertTrue("re-pins near bottom", InCallCaptionsLogic.pinAfterNewFinal(pinned = false, withinOneLineOfBottom = true))
        assertFalse("stays unpinned", InCallCaptionsLogic.pinAfterNewFinal(pinned = false, withinOneLineOfBottom = false))
    }

    @Test
    fun `showJumpToLive is the inverse of pinned`() {
        assertTrue(InCallCaptionsLogic.showJumpToLive(pinned = false))
        assertFalse(InCallCaptionsLogic.showJumpToLive(pinned = true))
    }

    @Test
    fun `shouldAutoScroll follows pinned`() {
        assertTrue(InCallCaptionsLogic.shouldAutoScroll(pinned = true))
        assertFalse(InCallCaptionsLogic.shouldAutoScroll(pinned = false))
    }

    // -------------------------------------------------------------- HELPERS

    @Test
    fun `transcript layout only when there is text to show, not for the no-engine note`() {
        assertEquals(false, InCallCaptionsLogic.hasTranscript(null))
        assertEquals(false, InCallCaptionsLogic.hasTranscript(snapshot(state = CaptionsState.UNAVAILABLE)))
        assertEquals(true, InCallCaptionsLogic.hasTranscript(snapshot(state = CaptionsState.UNAVAILABLE, segments = listOf(final(1)))))
        assertEquals(true, InCallCaptionsLogic.hasTranscript(snapshot()))
    }

    private fun snapshot(
        state: CaptionsState = CaptionsState.LIVE,
        segments: List<CaptionSegment> = emptyList(),
        partials: Map<CaptionDirection, CaptionPartial> = emptyMap(),
        pausedSides: Set<CaptionDirection> = emptySet(),
    ) = LiveCaptions(callKey = "call-1", state = state, segments = segments, partials = partials, pausedSides = pausedSides)

    private fun final(
        seq: Long,
        direction: CaptionDirection = NEAR,
        text: String = "final-$seq",
        tMs: Long = seq,
    ) = CaptionSegment(
        seq = seq,
        direction = direction,
        kind = CaptionKind.FINAL,
        text = text,
        tMs = tMs,
    )

    private fun gap(
        seq: Long,
        direction: CaptionDirection = NEAR,
        tMs: Long = seq,
    ) = CaptionSegment(
        seq = seq,
        direction = direction,
        kind = CaptionKind.GAP,
        text = "",
        tMs = tMs,
        endMs = tMs + 400,
    )

    private fun partial(
        direction: CaptionDirection,
        utteranceId: Long = 1,
        text: String = "partial-$direction",
        tMs: Long = 50,
    ) = CaptionPartial(
        direction = direction,
        utteranceId = utteranceId,
        text = text,
        tMs = tMs,
    )

    /**
     * Asserts the fields each reduce rule names. [tMs] is only checked when the
     * spec makes it unambiguous; pass null to leave it unpinned.
     */
    private fun assertLine(
        line: CaptionLine,
        id: String,
        direction: CaptionDirection?,
        text: String,
        isPartial: Boolean = false,
        isGap: Boolean = false,
        tMs: Long? = null,
    ) {
        assertEquals("id", id, line.id)
        assertEquals("direction", direction, line.direction)
        assertEquals("text", text, line.text)
        assertEquals("isPartial", isPartial, line.isPartial)
        assertEquals("isGap", isGap, line.isGap)
        if (tMs != null) {
            assertEquals("tMs", tMs, line.tMs)
        }
    }
}
