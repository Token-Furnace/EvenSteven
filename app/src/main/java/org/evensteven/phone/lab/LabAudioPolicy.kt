package org.evensteven.phone.lab

import org.evensteven.phone.routing.SipTarget

/**
 * #845 lab file audio policy: which local alerting/playback paths stay closed
 * while a lab session is armed or running.
 *
 * The mode is FILE-TO-FILE: the SDK's file player is the uplink and the file
 * recorder is the downlink, so no audio may reach a local output device
 * (earpiece, headset, speaker, Bluetooth) and the handset must not ring. The
 * SDK side is `Core.setUseFiles(true)`, which in liblinphone 5.4.129 drops the
 * playback, capture AND ring soundcards; this policy covers the app-level
 * paths the SDK does not own (ring controller, glyph vibration, custom
 * ringback MediaPlayer, DTMF tones, route requests). The call-eligibility
 * rule (outgoing only, PBX echo 600 only) lives in [LabAudioGate].
 *
 * Pure JVM: the whole guard matrix is unit-testable without Android.
 */
object LabAudioPolicy {

    /** True only for the PBX echo test extension after [LabAudioGate.normalizeEchoTarget]. */
    fun isPbxEchoTarget(raw: String): Boolean =
        LabAudioGate.normalizeEchoTarget(raw) == LAB_ECHO_TEST_NUMBER

    /**
     * Resolves [dialed] exactly like the engine ([SipTarget.resolve]) and
     * checks the user part, so the ringback guard agrees with the call-start
     * guard for bare `600`, `tel:600` and `sip:600@host`.
     */
    fun isPbxEchoDialed(dialed: String, localDomain: String): Boolean {
        val user = (SipTarget.resolve(dialed, localDomain) as? SipTarget.Result.Resolved)?.user
        return isPbxEchoTarget(user ?: dialed)
    }

    /**
     * While a lab session is armed or running for an account, its incoming
     * ringing is silenced entirely: no tone and no vibration. The ring
     * controller, the glyph manager and the #844 ring player all consult this.
     */
    fun incomingRingSuppressed(accountArmed: Boolean): Boolean = accountArmed

    /**
     * While a lab-fed call is active nothing may open or switch a playback
     * device (route requests, custom ringback, DTMF tones).
     */
    fun localPlaybackAllowed(labActive: Boolean): Boolean = !labActive

    /** Audio-route requests are ignored while a lab-fed call is active. */
    fun routeRequestIgnored(labActive: Boolean): Boolean = labActive
}
