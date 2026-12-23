package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionSpeed

/** Short on-device check whether a caption engine keeps up with both sides at once (#834). */
interface CaptionSpeedCheck {
    /**
     * Engine and model version. A stored result is only valid for the same key.
     * Null when the engine cannot run here; then [run] gives UNKNOWN.
     */
    val cacheKey: String?

    /**
     * Blocks for a bounded time; never call it on the main thread. [cancelled]
     * is asked all the time, also from other threads: return true as soon as a
     * call starts and this returns [CaptionSpeed.UNKNOWN] at once. UNKNOWN also
     * for no model, an error, a hot phone and a timeout: do not store that one.
     */
    fun run(cancelled: () -> Boolean): CaptionSpeed
}
