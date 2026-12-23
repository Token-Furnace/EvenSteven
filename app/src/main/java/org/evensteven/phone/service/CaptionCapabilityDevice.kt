package org.evensteven.phone.service

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import org.evensteven.phone.model.CaptionSpeed

/**
 * Device facts for [CaptionCapability.choose] (#834, Task A).
 *
 * Reads only cheap, non-blocking device facts (total RAM, usable space on
 * the files volume, ABI, SoC strings); it loads no model and starts no
 * engine. [storedSpeed] and [nemotronTooSlowForOneSide] must already be the
 * values of the stored Nemotron speed-check record, or UNKNOWN/false when
 * the stored record belongs to another engine or version.
 */
fun captionCapabilityFacts(
    context: Context,
    nemotronEngineBundled: Boolean,
    moonshineEngineBundled: Boolean,
    storedSpeed: CaptionSpeed = CaptionSpeed.UNKNOWN,
    nemotronTooSlowForOneSide: Boolean = false,
): CaptionCapabilityFacts {
    val appContext = context.applicationContext
    val memory = (appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
        ?.let { manager ->
            ActivityManager.MemoryInfo().also(manager::getMemoryInfo).totalMem
        } ?: 0L
    val freeBytes = runCatching {
        StatFs(appContext.filesDir.absolutePath).availableBytes
    }.getOrDefault(0L)
    // SOC_MANUFACTURER/SOC_MODEL exist only from API 31 (minSdk is 26).
    val soc = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Build.SOC_MANUFACTURER)
            add(Build.SOC_MODEL)
        }
        add(Build.HARDWARE)
        add(Build.BOARD)
    }.filter { !it.isNullOrBlank() }.joinToString(" ")
    return CaptionCapabilityFacts(
        abi = Build.SUPPORTED_ABIS.firstOrNull() ?: Build.CPU_ABI,
        totalRamBytes = memory,
        freeStorageBytes = freeBytes,
        soc = soc,
        nemotronEngineBundled = nemotronEngineBundled,
        moonshineEngineBundled = moonshineEngineBundled,
        storedSpeed = storedSpeed,
        nemotronTooSlowForOneSide = nemotronTooSlowForOneSide,
        computePath = CaptionCapability.computePathForSoc(soc),
    )
}
