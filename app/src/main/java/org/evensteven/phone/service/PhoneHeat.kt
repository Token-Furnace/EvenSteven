package org.evensteven.phone.service

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.io.File

/** Whether the phone is too hot for caption work that can wait (#834). */
class PhoneHeat(context: Context) {
    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(PowerManager::class.java)

    fun hot(): Boolean = tooHot(
        thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) powerManager.currentThermalStatus else null,
        skinHeadroom = ::skinHeadroom,
        processorSlowed = ::processorSlowed,
        batteryTenthsC = ::batteryTenthsC,
    )

    /** 1.0 = severe, made only from the skin temperature sensors; null when this phone has none. */
    private fun skinHeadroom(): Float? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            powerManager.getThermalHeadroom(0).takeIf { !it.isNaN() && it > 0f }
        } else {
            null
        }

    /** True when a processor core may not run at its full speed now, which is how a hot chip is cooled; null when unreadable. */
    private fun processorSlowed(): Boolean? = runCatching {
        File("/sys/devices/system/cpu").listFiles { f -> CORE.matches(f.name) }.orEmpty()
            .map { File(it, "cpufreq") }.filter { it.isDirectory }
            .map { speed(it, "scaling_max_freq") < speed(it, "cpuinfo_max_freq") }
            .takeIf { it.isNotEmpty() }?.any { it }
    }.getOrNull()

    private fun speed(folder: File, name: String): Long = File(folder, name).readText().trim().toLong()

    /** The last battery broadcast is sticky, so this registers nothing. */
    private fun batteryTenthsC(): Int? =
        appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }

    companion object {
        /** 40 C: charging or a warm pocket stays below it, a phone that slows itself down does not. */
        const val HOT_BATTERY_TENTHS_C = 400

        /** About 9 C below severe on the skin, and a battery at room or pocket temperature. */
        const val COOL_SKIN_HEADROOM = 0.7f
        const val COOL_BATTERY_TENTHS_C = 350

        private val CORE = Regex("cpu\\d+")

        /**
         * [thermalStatus] is null before Android 10, which cannot tell; the battery is the best sign there.
         *
         * The status is the worst of all sensors, and some measure no heat: a OnePlus on Android 11 kept
         * saying "severe" for the charge of an earlier empty battery. A hot status is put aside only when
         * the skin, the processor and the battery all say cool; one that is unknown or warm keeps it.
         * "Critical" and above always counts.
         */
        fun tooHot(
            thermalStatus: Int?,
            skinHeadroom: () -> Float? = { null },
            processorSlowed: () -> Boolean? = { null },
            batteryTenthsC: () -> Int?,
        ): Boolean =
            if (thermalStatus != null) {
                thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL || thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE && !(
                    skinHeadroom().let { it != null && it < COOL_SKIN_HEADROOM } &&
                        processorSlowed() == false &&
                        batteryTenthsC().let { it != null && it < COOL_BATTERY_TENTHS_C }
                    )
            } else {
                batteryTenthsC().let { it != null && it >= HOT_BATTERY_TENTHS_C }
            }
    }
}
