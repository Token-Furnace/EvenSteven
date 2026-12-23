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

    /**
     * Whether the battery is low enough that work which can wait should.
     * Same meaning as the write-up job's battery constraint: the system's own
     * low flag where it exists, else a low level while not charging.
     */
    fun batteryLow(): Boolean {
        val intent = stickyBatteryIntent() ?: return false
        return batteryLow(
            api = Build.VERSION.SDK_INT,
            extraLow = intent.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false),
            levelPercent = levelPercent(intent),
            charging = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1).let {
                it == BatteryManager.BATTERY_STATUS_CHARGING || it == BatteryManager.BATTERY_STATUS_FULL
            },
        )
    }

    /** The last battery broadcast is sticky, so this registers nothing. */
    private fun batteryTenthsC(): Int? =
        stickyBatteryIntent()
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }

    private fun stickyBatteryIntent(): Intent? =
        appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    private fun levelPercent(intent: Intent): Int? {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return null
        return level * 100 / scale
    }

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

        /** Level at or below which waiting work waits, on the systems without the low flag. */
        const val LOW_LEVEL_PERCENT = 15

        /**
         * [extraLow] is the sticky `EXTRA_BATTERY_LOW`, present from API 28;
         * before that the level decides, and only while not charging.
         */
        fun batteryLow(api: Int, extraLow: Boolean, levelPercent: Int?, charging: Boolean): Boolean =
            // 28 is Build.VERSION_CODES.P, the first version with the low flag.
            if (api >= 28) {
                extraLow
            } else {
                levelPercent != null && levelPercent <= LOW_LEVEL_PERCENT && !charging
            }
    }
}
