package org.evensteven.phone.sip

/**
 * Linphone 5.5.52, mswebrtc/mswebrtc_aec3.cc, MSWebrtcAEC3::process:
 * after capture starts, render drains only as microphone frames arrive. If
 * Android restarts capture we must bypass BEFORE the switch. Bypass forwards
 * both inputs independently. It cannot flush audio that is already queued.
 *
 * Never do this on speaker: bypass also sends the speaker's echo to the peer.
 * Only the call's software filter is changed. All access is on the engine thread.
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
    private val windows = mutableMapOf<String, Window>()

    private inner class Window(val key: String, val call: C, val deadline: Long) : Runnable {
        var failures = 0

        override fun run() {
            if (windows[key] !== this) return
            if (!isCurrent(key, call)) {
                forget(key)
                return
            }
            val restored = runCatching {
                setEnabled(call, true)
                enabled(call)
            }.getOrDefault(false)
            if (restored) {
                forget(key)
                return
            }
            // A setter can fail silently during a stream restart. Keep ownership
            // until readback succeeds or the SDK tears down this call's stream.
            failures++
            if (failures == 3) onFailure()
            if (!schedule(this, if (failures < 3) 100L else 1_000L)) {
                if (failures < 3) onFailure()
                forget(key) // The looper is exiting.
            }
        }
    }

    fun beforeChange(
        key: String, call: C, changing: Boolean, running: Boolean, builtIn: Boolean,
        from: AudioDeviceKind?, to: AudioDeviceKind?,
    ) {
        if (!isCurrent(key, call)) return
        if (from !in PRIVATE_OUTPUTS || to !in PRIVATE_OUTPUTS || builtIn || !running) {
            restoreNow(key)
            return
        }
        if (!changing) return
        val previous = windows[key]?.takeIf { it.call === call }
        if (previous != null && previous.failures > 0) return
        val wasEnabled = runCatching { enabled(call) }.getOrNull() ?: return
        if (!wasEnabled && previous == null) return // Already off for some other reason.

        val start = now()
        val window = Window(key, call, previous?.deadline ?: (start + MAX_MS))
        val delay = minOf(HOLD_MS, window.deadline - start)
        if (delay <= 0) {
            restoreNow(key)
            return
        }
        // Arm first. If posting fails, keep the old timer or leave EC on.
        if (!schedule(window, delay)) return
        forget(key)
        windows[key] = window
        if (!wasEnabled) return
        // A rebuild may replace the filter, or the SDK may ignore the setter
        // while it has none. Retry once before the move. A late bypass cannot
        // fix a backlog and would expose the peer to echo for no benefit.
        try {
            repeat(2) {
                setEnabled(call, false)
                if (!enabled(call)) return
            }
            forget(key) // Still enabled. Do not write to a future filter.
        } catch (_: Exception) {
            restoreNow(key) // The write may have succeeded before an error.
        }
    }

    fun restoreNow(key: String) {
        val window = windows[key] ?: return
        cancel(window)
        window.run()
    }

    /** AudioManager's communication device is shared by every call. */
    fun onSpeaker() = windows.keys.toList().forEach(::restoreNow)

    fun forget(key: String) {
        windows.remove(key)?.let(cancel)
    }

    fun clear() = windows.keys.toList().forEach(::forget)

    private companion object {
        // #831 microphone restarts measured up to 700 ms. Bound even a burst of switches.
        const val HOLD_MS = 800L
        const val MAX_MS = 2_500L
        val PRIVATE_OUTPUTS = setOf(
            AudioDeviceKind.EARPIECE, AudioDeviceKind.BLUETOOTH,
            AudioDeviceKind.WIRED_HEADSET, AudioDeviceKind.WIRED_HEADPHONES,
        )
    }
}
