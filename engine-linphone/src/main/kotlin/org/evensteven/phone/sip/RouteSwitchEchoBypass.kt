package org.evensteven.phone.sip

/**
 * Linphone 5.5.52, mswebrtc/mswebrtc_aec3.cc, MSWebrtcAEC3::process:
 * after capture starts, render drains only as microphone frames arrive. If
 * Android restarts capture we must bypass BEFORE the switch. Bypass forwards
 * both inputs independently. It cannot flush audio that is already queued.
 *
 * Only the current call's software filter is changed. While it is bypassed
 * a speaker may echo, so a repeated route report must not prolong the window.
 * All access (including timers) is on the engine thread.
 */
internal class RouteSwitchEchoBypass<C : Any>(
    private val now: () -> Long,
    private val schedule: (Runnable, Long) -> Boolean,
    private val cancel: (Runnable) -> Unit,
    private val isCurrent: (String, C) -> Boolean,
    private val enabled: (C) -> Boolean,
    private val setEnabled: (C, Boolean) -> Unit,
    private val onFailure: () -> Unit,
) {
    private class Window<C>(val call: C, val deadline: Long, val timer: Runnable)
    private val windows = mutableMapOf<String, Window<C>>()

    fun beforeChange(key: String, call: C, changing: Boolean, running: Boolean, builtIn: Boolean) {
        if (!changing || !running || builtIn || !isCurrent(key, call)) return
        val previous = windows[key]?.takeIf { it.call === call }
        val wasEnabled = runCatching { enabled(call) }.getOrNull() ?: return
        if (!wasEnabled && previous == null) return // Already off for some other reason.

        val start = now()
        val deadline = previous?.deadline ?: (start + MAX_MS)
        val delay = minOf(HOLD_MS, deadline - start)
        if (delay <= 0) {
            onHold(key)
            return
        }

        // Arm first. If the looper is stopping, keep the old timer or leave EC on.
        val timer = object : Runnable {
            override fun run() {
                if (windows[key]?.timer === this) restore(key, call, 1)
            }
        }
        if (!schedule(timer, delay)) return
        forget(key)
        windows[key] = Window(call, deadline, timer)
        // A stream rebuild may have replaced the filter since the previous change.
        if (wasEnabled && runCatching { setEnabled(call, false) }.isFailure) onHold(key)
    }

    /** Restore promptly when the live stream is being put on hold. */
    fun onHold(key: String) {
        val window = windows[key] ?: return
        restore(key, window.call, 1)
    }

    private fun restore(key: String, call: C, attempt: Int) {
        val window = windows[key] ?: return
        forget(key)
        if (!isCurrent(key, call)) return
        val restored = runCatching {
            setEnabled(call, true)
            enabled(call)
        }.getOrDefault(false)
        if (restored) return
        val retry = object : Runnable {
            override fun run() {
                if (windows[key]?.timer === this) restore(key, call, attempt + 1)
            }
        }
        if (attempt < 3 && schedule(retry, 100L)) {
            windows[key] = Window(call, window.deadline, retry)
        } else {
            onFailure()
        }
    }

    /** The SDK has torn down the stream. Never touch it from a late callback. */
    fun forget(key: String) {
        windows.remove(key)?.let { cancel(it.timer) }
    }

    fun clear() {
        windows.keys.toList().forEach(::forget)
    }

    private companion object {
        // #831 microphone restarts measured up to 700 ms. Bound even a burst of switches.
        const val HOLD_MS = 800L
        const val MAX_MS = 2_500L
    }
}
