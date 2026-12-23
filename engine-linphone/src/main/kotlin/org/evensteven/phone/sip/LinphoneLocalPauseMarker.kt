package org.evensteven.phone.sip

/**
 * Local-pause marker for the Linphone engine (issues #57/#58 interaction).
 *
 * Two consumers need different timings from the same marker:
 * - The DTMF guard must see a hold IMMEDIATELY on engine acceptance
 *   (between `pause() == 0` and the core's Paused callback the SDK
 *   returns 0 from sendDtmf while transmitting nothing — #58).
 * - The resume CONFIRMATION callback (`onSipLocalHoldChanged(false)`)
 *   must fire from the core's StreamsRunning transition. If the marker
 *   were cleared synchronously on resume acceptance, StreamsRunning
 *   would find nothing to remove and emit no callback — the
 *   coordinator's pending resume would never confirm and the UI would
 *   stick on "On hold" while media flows (device-proven #57 defect:
 *   5-tap burst, exactly one hold + one resume reINVITE on the wire,
 *   UI stale).
 *
 * Asymmetric semantics resolve both: hold-acceptance marks immediately;
 * resume-acceptance deliberately does NOT unmark — the marker clears only
 * at StreamsRunning, which reports whether a confirmation is owed.
 * During pending resume the DTMF guard stays conservative (refuses),
 * which is the safe direction for a few hundred milliseconds.
 *
 * Pure JVM (no Android imports) so the burst-tap timeline is unit-testable.
 */
internal class LinphoneLocalPauseMarker {

    private val pausedKeys = HashSet<String>()

    /** Engine accepted a pause command: mark synchronously (#58 DTMF guard). */
    fun onHoldAccepted(key: String) {
        pausedKeys += key
    }

    /**
     * Engine accepted a resume command: intentionally a no-op. The marker
     * clears only in [onStreamsRunning], whose return value drives the
     * confirmation callback. Clearing here would suppress that callback
     * and strand the UI (issue #57 step6 defect).
     */
    fun onResumeAccepted(key: String) {
        // Intentionally no state change — see class KDoc.
    }

    /** Core confirmed Paused: idempotent with [onHoldAccepted]. */
    fun onPausedConfirmed(key: String) {
        pausedKeys += key
    }

    /**
     * Core reached StreamsRunning.
     * @return true exactly once per hold cycle when the caller must emit
     * the local-resume confirmation callback.
     */
    fun onStreamsRunning(key: String): Boolean = pausedKeys.remove(key)

    /** DTMF guard view: true from hold-acceptance until StreamsRunning. */
    fun isLocallyPaused(key: String): Boolean = key in pausedKeys

    /** Call ended: drop any marker residue for the key. */
    fun onCallEnded(key: String) {
        pausedKeys -= key
    }
}
