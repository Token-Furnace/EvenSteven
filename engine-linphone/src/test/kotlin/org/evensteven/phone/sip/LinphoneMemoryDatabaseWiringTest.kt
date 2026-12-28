package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1525: the SDK's own database is in memory only, set before the core starts. */
class LinphoneMemoryDatabaseWiringTest {
    @Test
    fun sdkDatabaseIsInMemoryBeforeTheCoreStarts() {
        // A liblinphone Core cannot be built in a host test, so pin the wiring.
        val source = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()
        val memory = source.indexOf("\n        core.config.setString(\"storage\", \"uri\", \":memory:\")")
        assertTrue(memory in 0 until source.indexOf("        core.start()\n"))
    }
}
