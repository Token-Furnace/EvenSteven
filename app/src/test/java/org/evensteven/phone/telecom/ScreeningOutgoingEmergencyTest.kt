package org.evensteven.phone.telecom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ScreeningOutgoingEmergencyTest {
    private var noted = 0
    private fun run(number: () -> String?, isEmergency: (String) -> Boolean = { it == "EMERGENCY" }) =
        noteOutgoingEmergency(number, isEmergency) { noted++ }

    @Test fun `an outgoing emergency call is noted`() {
        run({ "EMERGENCY" })
        assertEquals(1, noted)
    }

    @Test fun `other and missing numbers are not noted`() {
        run({ "+15550100" })
        run({ "" })
        run({ null })
        assertEquals(0, noted)
    }

    @Test fun `a failing check never reaches Telecom`() {
        run({ error("no handle") })
        run({ "EMERGENCY" }, { error("no telephony") })
        noteOutgoingEmergency({ "EMERGENCY" }, { true }) { error("no storage") }
        assertEquals(0, noted)
    }

    private fun source(path: String) = File("src/main/java/org/evensteven/phone/$path").readText()

    @Test fun `the callback window is neither backed up nor lost in a restore`() {
        val keys = source("data/SettingsRepository.kt")
            .substringAfter("DEVICE_ONLY_KEYS = setOf(").substringBefore("\n        )")
        assertTrue(keys.contains("KEY_LAST_EMERGENCY_CALL_MS,"))
    }

    @Test fun `a failing SIP screening lets the call ring`() {
        assertTrue(source("service/UnifiedCallCoordinator.kt").contains("runCatching { screenSipCall(number, name, accountId) }"))
    }
}
