package org.evensteven.phone.ui.incall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfViewLayoutTest {

    @Test
    fun droppedPreviewGoesToTheNearestCorner() {
        assertEquals(SelfViewCorner.TOP_LEFT, SelfViewCorner.nearest(10f, 10f, 400f, 800f))
        assertEquals(SelfViewCorner.TOP_RIGHT, SelfViewCorner.nearest(390f, 10f, 400f, 800f))
        assertEquals(SelfViewCorner.BOTTOM_LEFT, SelfViewCorner.nearest(10f, 790f, 400f, 800f))
        assertEquals(SelfViewCorner.BOTTOM_RIGHT, SelfViewCorner.nearest(390f, 790f, 400f, 800f))
        // Dragged out of the window: still a corner.
        assertEquals(SelfViewCorner.TOP_LEFT, SelfViewCorner.nearest(-50f, -50f, 400f, 800f))
    }

    @Test
    fun movingWithoutDraggingVisitsEveryCorner() {
        assertEquals(4, generateSequence(SelfViewCorner.TOP_RIGHT) { it.next() }.take(4).toSet().size)
    }

    @Test
    fun previewStaysSmallOnEveryWindow() {
        for ((w, h) in listOf(320f to 480f, 360f to 780f, 780f to 360f, 412f to 915f, 1280f to 800f)) {
            val (pw, ph) = selfViewSizeDp(w, h)
            assertTrue("$w x $h covers too much", pw * ph <= 0.1f * w * h)
            assertEquals("follows the window shape", w > h, pw > ph)
        }
    }
}
