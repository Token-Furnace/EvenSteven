package org.evensteven.phone.service

import android.content.pm.ServiceInfo

// Standalone pure policy, following FullScreenIntentCompat: the mask decision
// stays testable with plain JUnit and SipForegroundService never invents a
// mask at a call site. There is deliberately no failure-driven switching here:
// a startForeground failure with the intended mask is logged and recorded by
// the caller, never retried with a different type (issue #2).

/**
 * Single source of truth for the foreground-service type mask each
 * [SipForegroundService] state intends to assert.
 *
 * Intended masks:
 * - [State.REGISTRATION_IDLE]: `specialUse` — keeping SIP registered so
 *   incoming calls can arrive is not a call and fits no other type. On
 *   Android 15+ `dataSync` and `phoneCall` may not be started from
 *   BOOT_COMPLETED, and `dataSync` is stopped after 6 h in 24 h.
 *   `specialUse` has neither limit; its purpose is declared in the manifest
 *   (`PROPERTY_SPECIAL_USE_FGS_SUBTYPE`). ACTIVE_* transitions re-assert
 *   phoneCall when a call actually exists (issue #2).
 * - [State.RINGING]: `null` — no-op. Ringing posts on the already-running
 *   service and makes no `startForeground` call, so callers must not pass
 *   this to `startForeground`.
 * - [State.ACTIVE_AUDIO]: `phoneCall`
 * - [State.ACTIVE_VIDEO]: `phoneCall|camera` iff the call is a video call
 *   **and** the `CAMERA` permission is granted, else `phoneCall`. A missing
 *   camera permission is not a failure: the camera bit is excluded here,
 *   upfront, before any `startForeground` attempt.
 * - [State.TEARDOWN_RESTORE]: `specialUse` (back to idle registration)
 *
 * The microphone type is never returned; specialUse is returned only for the two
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
        hasCameraPermission: Boolean
    ): Int? = when (state) {
        State.REGISTRATION_IDLE ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        State.RINGING -> null
        State.ACTIVE_AUDIO ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        State.ACTIVE_VIDEO ->
            if (isVideoCall && hasCameraPermission) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            }
        State.TEARDOWN_RESTORE ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
    }
}
