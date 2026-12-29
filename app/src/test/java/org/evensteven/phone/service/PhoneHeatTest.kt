package org.evensteven.phone.service

import android.os.PowerManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneHeatTest {
    @Test
    fun beforeAndroid10TheBatteryDecides() {
        assertTrue(PhoneHeat.tooHot(null) { PhoneHeat.HOT_BATTERY_TENTHS_C })
        assertFalse(PhoneHeat.tooHot(null) { PhoneHeat.HOT_BATTERY_TENTHS_C - 1 })
        assertFalse("no reading must not block the speed check for good", PhoneHeat.tooHot(null) { null })
    }

    @Test
    fun laterTheSystemDecidesAlone() {
        assertTrue(PhoneHeat.tooHot(PowerManager.THERMAL_STATUS_MODERATE) { 200 })
        assertFalse(PhoneHeat.tooHot(PowerManager.THERMAL_STATUS_LIGHT) { 450 })
    }

    /** The OnePlus of 29 December: status 3 only from the battery charge sensor. */
    @Test
    fun aHotStatusIsPutAsideOnlyWhenSkinProcessorAndBatteryAreCool() {
        fun hot(skin: Float?, slowed: Boolean?, battery: Int?, status: Int = PowerManager.THERMAL_STATUS_SEVERE) =
            PhoneHeat.tooHot(status, { skin }, { slowed }, { battery })
        assertFalse(hot(0.47f, false, 206))
        assertTrue("warm skin", hot(PhoneHeat.COOL_SKIN_HEADROOM, false, 206))
        assertTrue("slowed processor", hot(0.47f, true, 206))
        assertTrue("warm battery", hot(0.47f, false, PhoneHeat.COOL_BATTERY_TENTHS_C))
        assertTrue("no skin sensor", hot(null, false, 206))
        assertTrue("processor unreadable", hot(0.47f, null, 206))
        assertTrue("no battery reading", hot(0.47f, false, null))
        for (status in PowerManager.THERMAL_STATUS_CRITICAL..PowerManager.THERMAL_STATUS_SHUTDOWN) {
            assertTrue("status $status always counts", hot(0.47f, false, 206, status))
        }
        assertFalse("moderate", hot(0.47f, false, 206, PowerManager.THERMAL_STATUS_MODERATE))
        assertFalse("a cool status needs no second opinion", hot(null, null, null, PowerManager.THERMAL_STATUS_NONE))
    }
}
