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
        assertFalse("no reading must not block write-ups for good", PhoneHeat.tooHot(null) { null })
    }

    @Test
    fun laterTheSystemDecidesAlone() {
        assertTrue(PhoneHeat.tooHot(PowerManager.THERMAL_STATUS_MODERATE) { 200 })
        assertFalse(PhoneHeat.tooHot(PowerManager.THERMAL_STATUS_LIGHT) { 450 })
    }

    @Test
    fun fromAndroid9TheSystemLowFlagDecides() {
        // API 28+: EXTRA_BATTERY_LOW alone, whatever the level says.
        assertTrue(PhoneHeat.batteryLow(api = 28, extraLow = true, levelPercent = 80, charging = true))
        assertFalse(PhoneHeat.batteryLow(api = 28, extraLow = false, levelPercent = 3, charging = false))
        assertTrue(PhoneHeat.batteryLow(api = 34, extraLow = true, levelPercent = null, charging = false))
    }

    @Test
    fun beforeAndroid9ALowLevelWhileNotChargingDecides() {
        assertTrue(PhoneHeat.batteryLow(api = 27, extraLow = false, levelPercent = 15, charging = false))
        assertTrue(PhoneHeat.batteryLow(api = 27, extraLow = true, levelPercent = 0, charging = false))
        assertFalse(PhoneHeat.batteryLow(api = 27, extraLow = false, levelPercent = 16, charging = false))
        assertFalse("plugged in at 10 percent is not low", PhoneHeat.batteryLow(27, false, 10, charging = true))
        assertFalse("no reading must not block work for good", PhoneHeat.batteryLow(27, false, null, charging = false))
    }
}
