package org.evensteven.phone.ui.dialpad

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** #965: pins that the dialpad sheet scrolls, so Call is reachable in landscape. */
class DialpadSheetScrollTest {
    @Test
    fun sheetContentScrolls() {
        val source = File("src/main/java/org/evensteven/phone/ui/dialpad/DialpadSheet.kt").readText()
        assertTrue(source.contains(".verticalScroll(rememberScrollState())"))
    }
}
