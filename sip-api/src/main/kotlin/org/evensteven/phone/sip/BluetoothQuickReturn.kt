package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioRoute

/**
 * #831: Bluetooth tapped shortly after Phone or Speaker, while the old headset
 * link is still closing.
 *
 * Telecom then answers "Bluetooth audio already on", loses that old link a moment
 * later and falls back to the phone. It does not ask for the headset again (S20,
 * Android 13), so the call stays on the phone although the user chose Bluetooth.
 * This class decides when the app repeats the user's request: once per tap.
 *
 * It only covers that short window. Android does not say why it reports the phone,
 * so once the new link was up, a report of the phone is always obeyed.
 *
 * Times are elapsed-realtime milliseconds. Not thread safe: main thread only.
 */
class BluetoothQuickReturn {

    private var callId: String? = null
    private var leftAtMs: Long? = null
    private var requestedAtMs: Long? = null

    /** A repeat is planned and nothing has cancelled it. */
    var repeatPending: Boolean = false
        private set

    /**
     * The user (or the app on its own account) chose [route]. Ends any planned repeat.
     * [linkKept]: Bluetooth was chosen before the headset was released, so no old link
     * is closing and a report of the phone can only be a choice made elsewhere.
     */
    fun onRouteChosen(callId: String, route: AudioRoute, nowMs: Long, linkKept: Boolean = false) {
        if (this.callId != callId) reset()
        this.callId = callId
        repeatPending = false
        if (route != AudioRoute.BLUETOOTH) {
            leftAtMs = nowMs
            requestedAtMs = null
            return
        }
        val left = leftAtMs
        requestedAtMs = nowMs.takeIf { !linkKept && left != null && nowMs - left <= OLD_LINK_WINDOW_MS }
    }

    /**
     * Telecom reported [route]. True when the caller must plan the repeat,
     * [REPEAT_DELAY_MS] from now. [linkUp] means that Android has a live headset link.
     */
    fun onRouteReported(
        callId: String,
        route: AudioRoute,
        headsetAvailable: Boolean,
        linkUp: Boolean,
        nowMs: Long
    ): Boolean {
        val requested = requestedAtMs ?: return false
        if (this.callId != callId) return false
        // The fallback goes to the phone. Any other route is somebody's choice.
        val otherChoice = route != AudioRoute.BLUETOOTH && route != AudioRoute.EARPIECE
        if (!headsetAvailable || otherChoice || (route == AudioRoute.BLUETOOTH && linkUp)) {
            cancel()
            return false
        }
        if (route == AudioRoute.BLUETOOTH) {
            repeatPending = false // the report of the phone was an old one
            return false
        }
        if (repeatPending || nowMs - requested > FALLBACK_WINDOW_MS) return false
        repeatPending = true
        return true
    }

    /** The delay is over. True at most once per tap, and never for a held or ended call. */
    fun takeRepeat(callId: String?, callActive: Boolean): Boolean {
        val repeat = repeatPending && callActive && callId != null && this.callId == callId
        cancel()
        return repeat
    }

    private fun cancel() {
        requestedAtMs = null
        repeatPending = false
    }

    private fun reset() {
        cancel()
        callId = null
        leftAtMs = null
    }

    companion object {
        /** How long after leaving the headset its old link can still be closing. */
        const val OLD_LINK_WINDOW_MS = 2_000L

        /** How long after the request the fallback can arrive; the S20 took 0.8 s. */
        const val FALLBACK_WINDOW_MS = 2_000L

        /** Lets the old link finish closing (S20: 0.1 s after the fallback). */
        const val REPEAT_DELAY_MS = 300L
    }
}
