package org.evensteven.phone.service

import android.content.Context
import android.os.PowerManager
import org.evensteven.phone.model.CaptionPlan
import org.evensteven.phone.model.NearCaptions

/** How much captioning the phone's temperature allows (#834, CPU route). */
enum class CaptionHeat {
    NONE,

    /** Warm: the other person only, about half the work. */
    OTHER_ONLY,

    /** Hot: no decoding until it has cooled. */
    PAUSED,
    ;

    /** [plan] as far as this heat allows it; a warm phone asks no slow-phone question. */
    fun limit(plan: CaptionPlan): CaptionPlan = when (this) {
        NONE -> plan
        OTHER_ONLY -> plan.copy(near = NearCaptions.NONE, ask = false)
        PAUSED -> CaptionPlan(far = false, near = NearCaptions.NONE, ask = false)
    }
}

/**
 * Turns thermal readings into [CaptionHeat]. Steps up at once, steps down only
 * once the readings are clearly lower and [MIN_HOLD_MS] have passed, so the
 * captions do not switch on and off every few seconds.
 *
 * [status] is `PowerManager.currentThermalStatus`, [headroom]
 * `PowerManager.getThermalHeadroom` (1.0 = the SEVERE threshold, NaN = the
 * phone does not say).
 */
class HeatPolicy(private val nowMs: () -> Long) {
    var level: CaptionHeat = CaptionHeat.NONE
        private set
    private var changedAtMs = 0L

    fun onReading(status: Int, headroom: Float): CaptionHeat {
        // A NaN headroom fails every comparison, so the status decides alone.
        val now = when {
            status >= PowerManager.THERMAL_STATUS_SEVERE || headroom >= 1.0f -> CaptionHeat.PAUSED
            status >= PowerManager.THERMAL_STATUS_MODERATE || headroom >= 0.9f -> CaptionHeat.OTHER_ONLY
            else -> CaptionHeat.NONE
        }
        if (now > level) return change(now)
        if (now == level || nowMs() - changedAtMs < MIN_HOLD_MS) return level
        val cooled = when (level) {
            CaptionHeat.PAUSED -> status < PowerManager.THERMAL_STATUS_SEVERE && !(headroom >= 0.95f)
            CaptionHeat.OTHER_ONLY -> status < PowerManager.THERMAL_STATUS_MODERATE && !(headroom >= 0.85f)
            CaptionHeat.NONE -> false
        }
        return if (cooled) change(now) else level
    }

    private fun change(next: CaptionHeat): CaptionHeat {
        level = next
        changedAtMs = nowMs()
        return next
    }

    companion object {
        const val MIN_HOLD_MS = 20_000L

        /** How often a captioned call asks; Android rate-limits the headroom call to about once a second. */
        const val POLL_MS = 5_000L

        /** The two readings of this phone. */
        fun read(context: Context): Pair<Int, Float> {
            val power = context.getSystemService(PowerManager::class.java)
                ?: return PowerManager.THERMAL_STATUS_NONE to Float.NaN
            return power.currentThermalStatus to power.getThermalHeadroom(FORECAST_SECONDS)
        }

        private const val FORECAST_SECONDS = 10
    }
}
