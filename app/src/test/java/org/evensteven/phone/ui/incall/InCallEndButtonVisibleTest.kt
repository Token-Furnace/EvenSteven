package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #966, #1083: End must stay on screen at large font. The parts above it are
 * weighted and scroll, so the button is measured first; this pins that layout.
 */
class InCallEndButtonVisibleTest {
    private val source =
        File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt").readText()

    @Test
    fun contentAboveTheControlsGivesWayFirst() {
        val weighted = source.indexOf(".weight(1f)\n                    .fillMaxWidth()")
        val info = source.indexOf("InfoWithTranscript(infoHeight, Modifier.fillMaxWidth().verticalScroll(")
        assertTrue(weighted in 0 until info)
        assertTrue(info < source.indexOf("BOTTOM CONTROLS"))
    }

    @Test
    fun tilesScrollAndEndStaysOutsideTheScroll() {
        val tiles = source.indexOf(".weight(1f, fill = false)", source.indexOf("BOTTOM CONTROLS"))
        val closed = source.indexOf("if (controlsShown) 18.dp else 10.dp))")
        assertTrue(tiles in 0 until closed)
        assertTrue(closed < source.indexOf("InCallTags.HANGUP", closed))
    }
}
