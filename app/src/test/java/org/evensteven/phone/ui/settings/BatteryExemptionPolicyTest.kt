package org.evensteven.phone.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class BatteryExemptionPolicyTest {

    @Test
    fun `declared permission and direct dialog resolvable chooses direct dialog`() {
        assertEquals(
            BatteryExemptionTarget.DIRECT_DIALOG,
            BatteryExemptionPolicy.choose(
                hasDeclaredPermission = true,
                directResolvable = true,
                listResolvable = true,
            ),
        )
    }

    @Test
    fun `declared permission but direct not resolvable falls back to general list`() {
        assertEquals(
            BatteryExemptionTarget.GENERAL_LIST,
            BatteryExemptionPolicy.choose(
                hasDeclaredPermission = true,
                directResolvable = false,
                listResolvable = true,
            ),
        )
    }

    @Test
    fun `no declared permission never chooses direct dialog`() {
        assertEquals(
            BatteryExemptionTarget.GENERAL_LIST,
            BatteryExemptionPolicy.choose(
                hasDeclaredPermission = false,
                directResolvable = true,
                listResolvable = true,
            ),
        )
    }

    @Test
    fun `nothing resolvable falls back to app details`() {
        assertEquals(
            BatteryExemptionTarget.APP_DETAILS,
            BatteryExemptionPolicy.choose(
                hasDeclaredPermission = true,
                directResolvable = false,
                listResolvable = false,
            ),
        )
        assertEquals(
            BatteryExemptionTarget.APP_DETAILS,
            BatteryExemptionPolicy.choose(
                hasDeclaredPermission = false,
                directResolvable = true,
                listResolvable = false,
            ),
        )
    }
}
