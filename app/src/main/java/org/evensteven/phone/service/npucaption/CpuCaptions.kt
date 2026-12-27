package org.evensteven.phone.service.npucaption

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import org.evensteven.phone.BuildConfig

/**
 * Live captions on the CPU of a capable phone without a supported NPU (#834,
 * owner decision 2026-12-27). Same engine, gate and downloader as the NPU
 * route; only the model pack and the provider differ. Experimental: off in
 * release builds until it has been accepted on real phones.
 */
object CpuCaptions {
    val ENABLED: Boolean = BuildConfig.DEBUG

    /** A 6 GB phone reads about 5.4-5.9e9, a 4 GB phone at most 4.1e9. The model alone is 660 MB. */
    const val MIN_RAM_BYTES = 5_200_000_000L

    /** Loading 660 MB on the CPU takes longer than loading an NPU context binary. */
    const val LOAD_TIMEOUT_MS = 30_000L

    /** Whether this phone takes the CPU route: no NPU pack for its chip, 64-bit ARM, Android 12+, enough memory. */
    fun eligible(enabled: Boolean, arm64: Boolean, sdk: Int, totalMemBytes: Long, hasNpuPack: Boolean): Boolean =
        enabled && !hasNpuPack && arm64 && sdk >= Build.VERSION_CODES.S && totalMemBytes >= MIN_RAM_BYTES

    fun deviceRoute(context: Context): Boolean {
        val sdk = Build.VERSION.SDK_INT
        if (!ENABLED || sdk < Build.VERSION_CODES.S) return false
        val memory = ActivityManager.MemoryInfo()
        context.applicationContext.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
        val soc = Build.SOC_MODEL
        return eligible(
            enabled = true,
            arm64 = "arm64-v8a" in Build.SUPPORTED_ABIS.orEmpty(),
            sdk = sdk,
            totalMemBytes = memory.totalMem,
            hasNpuPack = soc != null && NpuModelPacks.forChip(soc) != null,
        )
    }
}
