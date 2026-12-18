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
 * - [State.REGISTRATION_IDLE]: `dataSync` — idle registration is not a
 *   call. The phoneCall type's prerequisites (default-dialer call context)
 *   are not reliably satisfiable for a BOOT_COMPLETED-originated start
 *   (cold-boot capture: startForeground(phoneCall) threw
 *   ForegroundServiceStartNotAllowedException, service stopped itself,
 *   process killed 'empty', registration never resumed — issue #2).
 *   dataSync is the boot-originated FGS type; ACTIVE_* transitions
 *   re-assert phoneCall when a call actually exists.
 * - [State.RINGING]: `null` — no-op. Ringing posts on the already-running
 *   service and makes no `startForeground` call, so callers must not pass
 *   this to `startForeground`.
 * - [State.ACTIVE_AUDIO]: `phoneCall`
 * - [State.ACTIVE_VIDEO]: `phoneCall|camera` iff the call is a video call
 *   **and** the `CAMERA` permission is granted, else `phoneCall`. A missing
 *   camera permission is not a failure: the camera bit is excluded here,
 *   upfront, before any `startForeground` attempt.
 * - [State.TEARDOWN_RESTORE]: `phoneCall`
 *
 * The microphone type is never returned; dataSync is returned only for
 * REGISTRATION_IDLE. The type constants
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
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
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
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
    }
}
