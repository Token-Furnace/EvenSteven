package org.evensteven.phone.sms

import org.evensteven.smsprovider.SmsRoleGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarrierReadAccessTest {
    @Test fun heldRoleSuppressesConflictingHandlerAfterRestart() {
        var lookups = 0
        val label = defaultTextingAppOtherThanOwn(SmsRoleGate { true }) {
            lookups++
            "Other messages"
        }
        assertNull(label)
        assertEquals(0, lookups)
    }

    @Test fun roleIsCheckedAgainAfterGainAndLoss() {
        var held = false
        val role = SmsRoleGate { held }
        fun label() = defaultTextingAppOtherThanOwn(role) { "Other messages" }

        assertEquals("Other messages", label())
        held = true
        assertNull(label())
        held = false
        assertEquals("Other messages", label())
    }

    @Test fun noKnownOtherAppDoesNotProduceABanner() {
        assertNull(defaultTextingAppOtherThanOwn(SmsRoleGate { false }) { null })
    }
}
