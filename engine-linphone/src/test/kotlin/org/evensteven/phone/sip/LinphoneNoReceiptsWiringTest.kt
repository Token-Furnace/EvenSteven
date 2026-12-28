package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1526: receipts and typing notices are switched off before the core starts. */
class LinphoneNoReceiptsWiringTest {
    @Test
    fun noticesAreClearedBeforeStart() {
        // A liblinphone Core cannot be built in a host test, so pin the wiring.
        val source = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()
        val clear = source.indexOf("core.imNotifPolicy?.clear()")
        assertTrue(clear in 0 until source.indexOf("        core.start()\n"))
    }
}
