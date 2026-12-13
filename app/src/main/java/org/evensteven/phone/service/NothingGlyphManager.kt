package org.evensteven.phone.service

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Nothing Phone Glyph Interface integration (zero external SDK dependency).
 */
class NothingGlyphManager(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var ringJob: Job? = null
    private var glyphManager: Any? = null

    val isNothingDevice: Boolean
        get() = Build.MANUFACTURER.equals("Nothing", ignoreCase = true) ||
            Build.BRAND.equals("Nothing", ignoreCase = true)

    fun startIncomingRing(enabled: Boolean) {
        if (!enabled) return
        stop()

        val vibrator = getVibrator()
        ringJob = scope.launch {
            val ketchumActive = tryOpenKetchum()
            val pattern = longArrayOf(0, 70, 90, 70, 220, 140, 90, 70, 500)
            val amplitudes = intArrayOf(0, 220, 0, 220, 0, 255, 0, 180, 0)

            while (isActive) {
                if (isNothingDevice && vibrator?.hasVibrator() == true) {
                    vibrator.vibrate(VibrationEffect.createWaveform(pattern, amplitudes, -1))
                }
                if (ketchumActive) {
                    pulseKetchumRingStep()
                }
                delay(1250L)
            }
        }
    }

    fun onCallConnected(enabled: Boolean) {
        stop()
        if (!enabled || !isNothingDevice) return
        getVibrator()?.vibrate(VibrationEffect.createOneShot(35, 160))
    }

    fun stop() {
        ringJob?.cancel()
        ringJob = null
        runCatching { getVibrator()?.cancel() }
        closeKetchum()
    }

    private fun getVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private fun tryOpenKetchum(): Boolean {
        if (!isNothingDevice) return false
        return try {
            val clazz = Class.forName("com.nothing.ketchum.GlyphManager")
            val getInstance = clazz.getMethod("getInstance", Context::class.java)
            val instance = getInstance.invoke(null, context) ?: return false
            glyphManager = instance
            clazz.getMethod("openSession").invoke(instance)
            true
        } catch (_: Throwable) {
            glyphManager = null
            false
        }
    }

    private fun pulseKetchumRingStep() {
        val mgr = glyphManager ?: return
        runCatching {
            val builderClass = Class.forName("com.nothing.ketchum.GlyphFrame\$Builder")
            val builder = builderClass.getDeclaredConstructor().newInstance()
            builderClass.getMethod("buildChannelA").invoke(builder)
            builderClass.getMethod("buildChannelC").invoke(builder)
            builderClass.getMethod("buildPeriod", Int::class.javaPrimitiveType).invoke(builder, 600)
            val frame = builderClass.getMethod("build").invoke(builder)

            val frameClass = Class.forName("com.nothing.ketchum.GlyphFrame")
            mgr.javaClass.getMethod("animate", frameClass).invoke(mgr, frame)
        }
    }

    private fun closeKetchum() {
        val mgr = glyphManager ?: return
        runCatching {
            mgr.javaClass.getMethod("turnOff").invoke(mgr)
            mgr.javaClass.getMethod("closeSession").invoke(mgr)
        }
        glyphManager = null
    }
}
