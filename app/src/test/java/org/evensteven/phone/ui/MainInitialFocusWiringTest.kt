package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1012 wiring pin: the focus sink stays ahead of the top-bar search field. */
class MainInitialFocusWiringTest {

    private val main: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt")
    ).first { it.exists() }.readText()

    @Test
    fun focusSinkPrecedesSearchField() {
        val topBar = main.substringAfter("topBar = {")
        val sink = topBar.indexOf("InitialFocusSink()")
        assertTrue("topBar must contain InitialFocusSink()", sink >= 0)
        assertTrue("sink must precede the search field", sink < topBar.indexOf("BasicTextField("))
    }
}
