package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #50: the warning is on the voice and the video screen, with one condition. Behaviour: VideoCallScreenTest. */
class UnencryptedCallBannerPlacementTest {

    private val screen = "src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt"
        .let { path -> listOf(File(path), File("app/$path")).first { it.exists() } }
        .readText()

    @Test
    fun bothCallScreensShowTheWarningForTheSameState() {
        assertEquals(2, Regex("UnencryptedCallBanner\\(call\\.protection\\)").findAll(screen).count())
        assertEquals(2, Regex("[^.\\w]UnencryptedCallBanner\\(").findAll(screen).count())
    }

    @Test
    fun onTheVideoScreenItIsTheFirstNoticeAndHasNoOtherCondition() {
        val notices = screen.substringAfter("notices = {").lines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("//") }
        assertTrue(notices.first(), notices.first() == "UnencryptedCallBanner(call.protection)")
    }
}
