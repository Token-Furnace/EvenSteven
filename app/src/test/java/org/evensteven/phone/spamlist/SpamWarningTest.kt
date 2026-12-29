package org.evensteven.phone.spamlist

import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.LookupBudget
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

    @Test fun allowedNationalNumberSuppressesWarningOnlyOnItsOwnPlan() {
        val config = on.copy(explicitAllow = setOf("02040012345"))
        assertFalse(mayWarn("+642040012345", config, false, "NZ"))
        assertTrue(mayWarn("+642040012345", config, false, "GB"))
    }

    @Test fun contactsRecentlyDialledAndFailedLookupsGiveNoWarning() {
        fun stranger(identity: () -> CallerIdentity = { CallerIdentity.Unsaved }, dialled: () -> Boolean = { false }) =
            isStranger(LookupBudget(10_000), dialled, identity)
        assertTrue(stranger())
        assertFalse(stranger(dialled = { true }))
        assertFalse(stranger(dialled = { error("call log not readable") }))
        assertFalse(stranger(identity = { CallerIdentity.Saved("Clinic") }))
        assertFalse(stranger(identity = { error("contacts not readable") }))
        assertFalse(isStranger(LookupBudget(0), { false }, { CallerIdentity.Unsaved }))
    }

    @Test fun emergencyCallbackIsNeverLabelled() =
        assertFalse(mayWarn("+12025550143", on, afterEmergencyCall = true))
}
