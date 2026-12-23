package org.evensteven.phone.telecom

import org.junit.Assert.assertEquals
import org.junit.Test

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
}
