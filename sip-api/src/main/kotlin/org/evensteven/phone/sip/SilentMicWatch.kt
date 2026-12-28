package org.evensteven.phone.sip

/**
 * Notices a running call whose microphone never opened, and says when to open it again (#1564).
 *
 * Android refuses the microphone to an app that is not on screen. A call answered a few seconds
 * after Home was pressed therefore starts without one, and nothing opens it later: no sound packet
 * leaves the phone for the whole call. An open microphone always sends packets, a quiet room too.
 *
 * Fed once a second with the engine's count of sent sound packets. Pure, so a unit test can run it.
 */
class SilentMicWatch {

    private var lastSent = 0L
    private var silentTicks = 0
    private var attempts = 0

    /** Call held or microphone muted: nothing is expected to leave the phone. */
    fun pause(sent: Long? = null) {
        silentTicks = 0
        if (sent != null) lastSent = sent
    }

    /**
     * @param sent sound packets sent so far, null when the engine has no figure
     * @param micAllowed the app is on screen and has the microphone permission
     * @return true when the engine should open the microphone again now
     */
    fun onTick(sent: Long?, micAllowed: Boolean): Boolean {
        if (sent == null) {
            silentTicks = minOf(silentTicks, 0) // only silence we can count, second after second
            return false
        }
        if (sent != lastSent) {
            // Also after a restart of the stream, when the count starts again at 0.
            pause(sent)
            return false
        }
        silentTicks++
        // Silence off screen counts too, so the call recovers soon after its screen appears.
        if (!micAllowed || silentTicks < SILENT_TICKS || attempts >= MAX_ATTEMPTS) return false
        attempts++
        silentTicks = -SETTLE_TICKS
        return true
    }

    companion object {
        /** Seconds without a packet before the microphone counts as not open. */
        const val SILENT_TICKS = 2

        /** Extra seconds a reopened microphone gets before the next attempt. */
        const val SETTLE_TICKS = 3

        /** Each attempt interrupts the call for a moment, so there is a limit per call. */
        const val MAX_ATTEMPTS = 3
    }
}
