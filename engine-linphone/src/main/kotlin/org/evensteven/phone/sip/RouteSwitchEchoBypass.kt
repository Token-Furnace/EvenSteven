package org.evensteven.phone.sip

/**
 * #831: keeps the far end's speech on time and whole when the audio route
 * changes during a call.
 *
 * Linphone's software echo canceller (mswebrtc `aec.c`, SDK 5.4.129) hands
 * the far end's sound to the loudspeaker only when sound from the microphone
 * arrives. A route change restarts the microphone; the far end's sound that
 * comes in meanwhile stays queued in the canceller. Playback is then late for
 * good, and once the queue is over its limit the SDK drops speech to catch up.
 *
 * In bypass the canceller passes both directions straight through, so nothing
 * queues. It is bypassed from just before the change until [HOLD_MS] after the
 * last one. In that time the far end may hear some echo on speaker.
 *
 * The player rebuild after a switch to Bluetooth (schedulePlayerRebuild in
 * LinphoneEngine) replaces the canceller, and the new one is not bypassed.
 * It starts with an empty queue: until the first microphone frame it discards
 * the far end's sound (`aec.c`, `echostarted`).
 *
 * Phones whose built-in echo canceller Linphone uses have no such filter in
 * the call; there this has no effect. Call from one thread only.
 */
internal class RouteSwitchEchoBypass(
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit,
) {
    /** Newest change per call; only its timer may end the bypass. */
    private val newest = HashMap<String, Int>()
    private var counter = 0

    /**
     * [isEnabled] and [setEnabled] read and set the call's echo cancellation.
     * [isAlive] is asked before the restore. A call that has cancellation
     * switched off for another reason is left alone.
     */
    fun onRouteChange(
        key: String,
        isEnabled: () -> Boolean,
        setEnabled: (Boolean) -> Unit,
        isAlive: () -> Boolean,
    ) {
        if (key !in newest) {
            if (!isEnabled()) return
            setEnabled(false)
        }
        val mine = ++counter
        newest[key] = mine
        schedule(HOLD_MS) {
            if (newest[key] == mine) {
                newest.remove(key)
                if (isAlive()) setEnabled(true)
            }
        }
    }

    companion object {
        /** Longer than the microphone restarts measured for #831 (up to about 0.7 s). */
        const val HOLD_MS = 2_500L
    }
}
