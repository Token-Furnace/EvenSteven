package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** #966: pins the font cap on the places that cut text off at font scale 2.0. */
class CappedFontScaleTest {
    @Test
    fun sidewaysHeaderCapsTheFontScale() {
        val screen = File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt").readText()
        assertTrue(screen.contains("CappedFontScale(enabled = compactHeader) {"))
    }

    @Test
    fun fixedPlacesCapTheFontScale() {
        val dir = "src/main/java/org/evensteven/phone/ui/"
        listOf(
            "dialpad/DialpadKeypad.kt",
            "dialpad/DialpadSheet.kt",
            "incall/InCallScreen.kt",
            "incall/InCallControlTile.kt"
        ).forEach { file ->
            assertTrue(file, File(dir + file).readText().contains("CappedFontScale {"))
        }
    }
}
