package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** #982: rotating must not recreate MainActivity, so open dialogs keep what was typed. */
class MainActivityRotationTest {

    @Test
    fun mainActivityHandlesRotationItself() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val block = manifest.substringAfter("android:name=\".ui.MainActivity\"").substringBefore('>')
        val handled = Regex("""android:configChanges="([^"]*)"""").find(block)?.groupValues?.get(1)
            .orEmpty().split('|')
        assertTrue(handled.containsAll(listOf("orientation", "screenSize", "screenLayout", "smallestScreenSize")))
    }
}
