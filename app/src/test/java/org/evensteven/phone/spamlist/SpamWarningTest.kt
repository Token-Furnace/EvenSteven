package org.evensteven.phone.spamlist

import org.evensteven.phone.screening.ScreeningConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpamWarningTest {
    private val on = ScreeningConfig(enabled = true)

    @Test fun warnsOnlyWithScreeningOnAndTheNumberNotAllowed() {
        assertTrue(mayWarn("+12025550143", on, afterEmergencyCall = false))
        assertFalse(mayWarn("+12025550143", ScreeningConfig(enabled = false), afterEmergencyCall = false))
        assertFalse(mayWarn("+12025550143", on.copy(explicitAllow = setOf("202-555-0143")), afterEmergencyCall = false))
    }

    @Test fun emergencyCallbackIsNeverLabelled() =
        assertFalse(mayWarn("+12025550143", on, afterEmergencyCall = true))
}
