package org.evensteven.phone.service

import android.content.pm.ServiceInfo

// Standalone pure policy, following FullScreenIntentCompat: the mask decision
// stays testable with plain JUnit and SipForegroundService never invents a
// mask at a call site. There is deliberately no failure-driven switching here:
// a startForeground failure with the intended mask is logged and recorded by
// the caller, never retried with a different type (issue #2). One exception:
// Android 14+ refuses the microphone or camera type to an app that is off
// screen, and a call must keep its service then, so the caller drops only the
// refused bit, logs it, and asks again when the app is on screen.

/**
 * Single source of truth for the foreground-service type mask each
 * [SipForegroundService] state intends to assert.
 *
 * Intended masks:
 * - [State.REGISTRATION_IDLE]: `specialUse` — keeping SIP registered so
 *   incoming calls can arrive is not a call and fits no other type. The
 *   start is boot-originated (`BootReceiver`), and apps targeting
 *   Android 15+ may not launch `dataSync`, `phoneCall`, or `camera` from
 *   a BOOT_COMPLETED broadcast receiver, which rules them out for a
 *   boot-originated start; `specialUse` is not on that restricted list,
 *   but no Android page checked states an explicit BOOT_COMPLETED
 *   exemption or a time limit for it (follow-up page to check:
 *   "Restrictions on BOOT_COMPLETED broadcast receivers launching
 *   foreground services"). For apps targeting Android 15+, background
 *   `dataSync` and `mediaProcessing` foreground services each have a
 *   separate 6 h in 24 h timeout budget
 *   (https://developer.android.com/develop/background-work/services/fgs/timeout),
 *   so `dataSync` is ruled out for the boot-originated idle start both as
 *   BOOT_COMPLETED-restricted and as time-limited.
 *   Its purpose is declared in the manifest
 *   (`PROPERTY_SPECIAL_USE_FGS_SUBTYPE`). ACTIVE_* transitions re-assert
 *   phoneCall when a call actually exists (issue #2).
 * - [State.RINGING]: `null` — no-op. Ringing posts on the already-running
 *   service and makes no `startForeground` call, so callers must not pass
 *   this to `startForeground`.
 * - [State.ACTIVE_AUDIO]: `phoneCall`, plus `microphone` iff `RECORD_AUDIO` is
 *   granted. Android counts the microphone as "while in use": without this
 *   type it silences the call's recorder as soon as the app is off screen or
 *   the screen is off, and the other side hears nothing.
 * - [State.ACTIVE_VIDEO]: `phoneCall|camera` iff the call is a video call
 *   **and** the `CAMERA` permission is granted, else `phoneCall`; `microphone`
 *   as for ACTIVE_AUDIO. A missing
 *   camera permission is not a failure: the camera bit is excluded here,
 *   upfront, before any `startForeground` attempt.
 * - [State.TEARDOWN_RESTORE]: `specialUse` (back to idle registration)
 *
 * microphone is returned only for the ACTIVE_* states, specialUse only for the two
 * idle states. The type constants
 * are compile-time constants, so this file stays unit-testable without
 * loading an Android service class.
 */
object FgsTypePolicy {

    enum class State {
        REGISTRATION_IDLE,
        RINGING,
        ACTIVE_AUDIO,
        ACTIVE_VIDEO,
        TEARDOWN_RESTORE
    }

    fun stateMask(
        state: State,
        isVideoCall: Boolean,
        hasCameraPermission: Boolean,
        hasMicrophonePermission: Boolean
    ): Int? = when (state) {
        State.REGISTRATION_IDLE ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        State.RINGING -> null
        State.ACTIVE_AUDIO ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or microphone(hasMicrophonePermission)
        State.ACTIVE_VIDEO ->
            if (isVideoCall && hasCameraPermission) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or microphone(hasMicrophonePermission)
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or microphone(hasMicrophonePermission)
            }
        State.TEARDOWN_RESTORE ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
    }

    /**
     * Whether a startForeground failure is Android refusing the type for
     * a background/off-screen start (issue #2, emulator API 36): the
     * SecurityException older releases throw for microphone/camera types,
     * or ForegroundServiceStartNotAllowedException (an
     * IllegalStateException) where the platform routes the refusal there
     * instead. Name-based (matching recordFgsFailure's cause category) so
     * host tests need no API-31 class reference. Other failures are NOT
     * type refusals: never retry those with a different mask.
     */
    fun isStartRefused(causeCategory: String?): Boolean = when (causeCategory) {
        "SecurityException", "ForegroundServiceStartNotAllowedException" -> true
        else -> false
    }

    fun hasMicrophone(mask: Int): Boolean = mask and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0

    /** What is left of [mask] when Android refuses the microphone type to a call that starts off screen. */
    fun withoutMicrophone(mask: Int): Int = mask and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE.inv()

    fun hasCamera(mask: Int): Boolean = mask and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA != 0

    /** What is left of [mask] when Android refuses the camera type to a call that starts off screen. */
    fun withoutCamera(mask: Int): Int = mask and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA.inv()

    private fun microphone(granted: Boolean): Int =
        if (granted) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
}
