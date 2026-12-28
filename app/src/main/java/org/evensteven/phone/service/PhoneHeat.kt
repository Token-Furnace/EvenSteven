package org.evensteven.phone.service

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

/** Whether the phone is too hot for caption work that can wait (#834). */
class PhoneHeat(context: Context) {
    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(PowerManager::class.java)

    fun hot(): Boolean = tooHot(
        thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) powerManager.currentThermalStatus else null,
        batteryTenthsC = ::batteryTenthsC,
    )

    /** The first step of Android's heat scale; before Android 10 nothing tells. */
    fun warm(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
        powerManager.currentThermalStatus >= PowerManager.THERMAL_STATUS_LIGHT

    /** The last battery broadcast is sticky, so this registers nothing. */
    private fun batteryTenthsC(): Int? =
        appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }

    companion object {
        /** 40 C: charging or a warm pocket stays below it, a phone that slows itself down does not. */
        const val HOT_BATTERY_TENTHS_C = 400

        /** [thermalStatus] is null before Android 10, which cannot tell; the battery is the best sign there. */
        fun tooHot(thermalStatus: Int?, batteryTenthsC: () -> Int?): Boolean =
            if (thermalStatus != null) {
                thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
            } else {
                batteryTenthsC().let { it != null && it >= HOT_BATTERY_TENTHS_C }
            }
    }
}
