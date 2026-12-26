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
}
