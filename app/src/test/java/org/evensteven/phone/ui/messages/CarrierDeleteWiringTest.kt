package org.evensteven.phone.ui.messages

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #1014: all three delete buttons reach the SIM store, and a failure is shown. */
class CarrierDeleteWiringTest {

    private val source = listOf(
        File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun everyDeleteButtonDeletesSimTextsOrSaysItCouldNot() {
        assertEquals(2, Regex("""CarrierSmsHistoryHolder\.deleteThread\(""").findAll(source).count())
        assertEquals(1, Regex("""CarrierSmsHistoryHolder\.deleteMessage\(""").findAll(source).count())
        val helper = source.substringAfter("private fun deleteCarrierTexts(")
        assertTrue(helper.contains("Thread {"))
        assertTrue(helper.contains("R.string.messages_delete_failed"))
    }
}
