package org.evensteven.phone.sip

import android.annotation.SuppressLint
import android.os.Build

/**
 * Lab only, compiled into debug builds only (release has an empty twin):
 * emulators have no video processor, so H.264 may run in software there.
 * Phones run debug builds too, so both conditions are needed.
 * `setprop debug.evensteven.video.allow_sw off` withdraws the allowance to
 * exercise the no-hardware path. It is read every time.
 */
internal object LabSoftwareVideo {
    private const val SWITCH = "debug.evensteven.video.allow_sw"

    fun codecs(): Set<String> = codecs(Build.HARDWARE, switchValue())

    fun codecs(hardware: String, switch: String): Set<String> =
        if (hardware in setOf("ranchu", "goldfish") && !switch.trim().equals("off", ignoreCase = true)) {
            setOf("H264")
        } else {
            emptySet()
        }

    @SuppressLint("PrivateApi")
    private fun switchValue(): String = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, SWITCH) as String
    }.getOrDefault("")
}
