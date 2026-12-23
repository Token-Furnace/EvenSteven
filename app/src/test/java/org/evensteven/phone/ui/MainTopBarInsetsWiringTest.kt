package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #846 landscape insets wiring pin: the shared topBar Column (search row,
 * settings gear) must pad BOTH the status bar (top) and the horizontal
 * safe-drawing insets, so in landscape with 3-button navigation the side
 * navigation bar cannot cover the gear/search icon. Source-pin style, per
 * InCallStrictErrorSurfaceTest; visual proof is s20-coord's S20 retest.
 */
class MainTopBarInsetsWiringTest {

    private val main: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt")
    ).first { it.exists() }.readText()

    private fun String.flat(): String = replace(Regex("\\s+"), " ")

    @Test
    fun topBarColumnPadsStatusAndHorizontalSafeDrawing() {
        val topBar = main.substringAfter("topBar = {").substringBefore("RemoteControlIndicatorBanner").flat()
        assertTrue("topBar Column must keep statusBarsPadding", topBar.contains(".statusBarsPadding()"))
        assertTrue(
            "topBar Column must add horizontal safe-drawing insets (#846 landscape nav bar)",
            topBar.contains(".windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))")
        )
        assertTrue(
            "statusBars padding must come before horizontal safe-drawing (top inset not doubled)",
            topBar.indexOf(".statusBarsPadding()") < topBar.indexOf(".windowInsetsPadding(")
        )
        for (imp in listOf(
            "import androidx.compose.foundation.layout.WindowInsets",
            "import androidx.compose.foundation.layout.WindowInsetsSides",
            "import androidx.compose.foundation.layout.safeDrawing",
            "import androidx.compose.foundation.layout.only",
            "import androidx.compose.foundation.layout.windowInsetsPadding"
        )) {
            assertTrue("missing import: $imp", main.contains(imp))
        }
    }
}
