package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioRoute

/**
 * #1460: what to tell the user when the Bluetooth headset is late or lost, and
 * when to try it once more. Pure, sampled while a SIP call lives. The times are
 * first proposals, to be tuned from link logs.
 *
 * "Wanted" is latched here: when the headset audio drops, Telecom moves the call
 * to the earpiece and reports that as the route, which is not the user's choice.
 * The user's own tap ([userPicked]) clears it, and so does a route to the
 * loudspeaker or a wired headset, which no dropped link causes.
 */
object BluetoothHeadsetNoticePolicy {

    enum class Notice { NONE, CONNECTING, NOT_CONNECTED, LOST }

    data class Result(
        val notice: Notice, val retry: Boolean = false, val restore: Boolean = false,
        val recheckAfterMs: Long? = null
    )

    /** Kept by the caller, one per call. */
    data class State(
        val wanted: Boolean = false,
        val userLeft: Boolean = false,
        val everUp: Boolean = false,
        val downSinceMs: Long? = null,
        /** One retry per call. */
        val retryDone: Boolean = false,
        /**
         * #1477 TWOREPAIRS correction: Android or the app sent this call to
         * Bluetooth (requestedAudioRoute BLUETOOTH). Remembered per call at the
         * moment it happens, so the first check counts the headset as wanted
         * even when the route already says phone again.
         */
        val bluetoothSent: Boolean = false,
        val manualPickAtMs: Long? = null
    )

    private const val REFUSAL_SETTLE_MS = 500L
    const val CONNECTING_AFTER_MS: Long = 1_500L
    const val RETRY_AT_MS: Long = 4_000L
    /** Shri DECIDED (39857600): ~5 s failure instead of the draft's 8 s. */
    const val NOT_CONNECTED_AFTER_MS: Long = 5_000L
    const val LOST_AFTER_DOWN_MS: Long = 1_000L

    /** The user's own tap on an output. A new headset pick starts the wait again. */
    fun userPicked(state: State, bluetooth: Boolean, nowMs: Long): State =
        State(
            wanted = bluetooth, userLeft = !bluetooth, retryDone = state.retryDone,
            // A pick of Phone or Speaker ends the Bluetooth-sent memory too.
            bluetoothSent = bluetooth, manualPickAtMs = nowMs.takeIf { bluetooth }
        )

    /**
     * #1477 TWOREPAIRS correction: remember that Android or the app sent this
     * call to Bluetooth, at the moment requestedAudioRoute says BLUETOOTH. A late
     * report after the user picked Phone or Speaker does not count.
     */
    fun markBluetoothRequested(state: State): State =
        if (state.userLeft) state else state.copy(bluetoothSent = true)

    /**
     * @param headsetUp headset audio link is up; null = cannot tell (say nothing)
     * @param route the call's requested route
     * @param callActive answered and not held
     * @param headsetConnected a call headset that is not a watch is connected; only
     *   asked while the call does not count as wanted yet
     */
    fun tick(
        nowMs: Long,
        state: State,
        headsetUp: Boolean?,
        route: AudioRoute?,
        callActive: Boolean,
        headsetConnected: Boolean = false,
        status: HeadsetStatusRecorder.Snapshot = HeadsetStatusRecorder.Snapshot()
    ): Pair<Result, State> {
        val elsewhere = route == AudioRoute.SPEAKER || route == AudioRoute.WIRED_HEADSET
        // Being sent to Bluetooth is not enough: with only a watch connected
        // there is no headset to wait for. Only the user's own pick needs no check.
        val sent = state.bluetoothSent || (route == AudioRoute.BLUETOOTH && !state.userLeft)
        val wanted = !elsewhere && (state.wanted || (sent && headsetConnected))
        val quiet = Result(Notice.NONE)
        if (!callActive) {
            return quiet to state.copy(wanted = wanted, everUp = false, downSinceMs = null, manualPickAtMs = null)
        }
        if (!wanted || headsetUp == null) {
            return quiet to state.copy(wanted = wanted, downSinceMs = null,
                manualPickAtMs = state.manualPickAtMs.takeIf { wanted })
        }
        if (headsetUp) return quiet to state.copy(wanted = true, everUp = true, downSinceMs = null, manualPickAtMs = null)

        val since = state.downSinceMs ?: nowMs
        val downMs = nowMs - since
        val next = state.copy(wanted = true, downSinceMs = since)
        if (state.everUp) {
            return Result(if (downMs >= LOST_AFTER_DOWN_MS) Notice.LOST else Notice.NONE) to next
        }
        val notice = when {
            downMs >= NOT_CONNECTED_AFTER_MS -> Notice.NOT_CONNECTED
            downMs >= CONNECTING_AFTER_MS -> Notice.CONNECTING
            else -> Notice.NONE
        }
        // A manual 11 -> 10 may immediately be followed by Android trying again.
        // Keep the notice clock independent, and re-read the latest states at settle.
        val tap = state.manualPickAtMs
        val at = status.audioAtMs
        if (tap != null && at != null && at > tap && status.audioPrevious == 11 && status.audioState == 10) {
            if ((status.scoAtMs ?: 0L) >= at && (status.scoState == 1 || status.scoState == 2)) {
                return Result(notice) to next
            }
            val remaining = REFUSAL_SETTLE_MS - (nowMs - at)
            if (remaining > 0) return Result(notice, recheckAfterMs = remaining) to next
            return Result(notice, restore = true) to next.copy(manualPickAtMs = null, retryDone = true)
        }
        val retry = !state.retryDone && downMs >= RETRY_AT_MS && downMs < NOT_CONNECTED_AFTER_MS
        val restore = notice == Notice.NOT_CONNECTED && HeadsetStatusRecorder.refusedVoiceLink(status, tap)
        return Result(notice, retry, restore) to next.copy(retryDone = state.retryDone || retry)
    }
}
