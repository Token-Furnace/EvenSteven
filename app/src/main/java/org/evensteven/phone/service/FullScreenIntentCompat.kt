package org.evensteven.phone.service

import android.app.NotificationManager
import android.content.Context
import android.os.Build

// Shared by SipForegroundService and CellularCallManager (which already depends on this
// package): a standalone file avoids coupling cellular to the foreground service, and the
// pure decision below stays testable with plain JUnit (no Android service class loading).

/** How an eligible incoming call should be presented by the notification builders. */
enum class IncomingPresentation {
    FULL_SCREEN,
    NOTIFICATION
}

/** Pure decision: FSI usability is platform-gated only from API 34 (UPSIDE_DOWN_CAKE). */
fun shouldSetFullScreenIntent(sdkInt: Int, canUseFullScreenIntentRaw: Boolean): Boolean =
    sdkInt < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || canUseFullScreenIntentRaw

/**
 * Transcribes the current full-screen-vs-notification condition shared by
 * SipForegroundService.showIncomingCallNotification and
 * CellularCallManager.postCellularNotification: both currently set the
 * full-screen intent iff canFsi is true, regardless of keyguard state.
 * isKeyguardLocked stays explicit so the matrix pins that it does not gate FSI.
 */
fun incomingPresentation(canFsi: Boolean, isKeyguardLocked: Boolean): IncomingPresentation =
    if (canFsi) IncomingPresentation.FULL_SCREEN else IncomingPresentation.NOTIFICATION

/**
 * Pure gate for launching InCallActivity directly (the FSI-equivalent
 * presentation) instead of leaving the notification as the surface.
 * A direct launch is allowed when the platform allows FSI, or when
 * the device is unlocked and interactive (screen on) so the user is
 * facing the device. Locked or screen-off without FSI must not launch:
 * the notification is the surface in that state. The exception is
 * [notificationsDenied] (#1402): the notification cannot be the surface
 * then, so the launch is requested anyway and the platform (background
 * activity launch rules) still decides whether it may appear.
 * Non-incoming calls never launch through this predicate; they are not
 * FSI presentations.
 */
fun shouldLaunchDirectActivity(
    isIncoming: Boolean,
    canFsi: Boolean,
    isLocked: Boolean,
    isScreenOff: Boolean,
    notificationsDenied: Boolean = false
): Boolean = isIncoming && (notificationsDenied || canFsi || (!isLocked && !isScreenOff))

/**
 * #1569: whether "Answer" in a SIP call's notification opens the call screen, which then
 * answers, or only sends a broadcast. A broadcast leaves the app in the background, where
 * Android blocks opening the call screen. On a locked phone the broadcast stays: Android asks
 * for the PIN before a notification button may open a screen, and a call must stay answerable
 * without it.
 */
fun answerOpensCallScreen(isKeyguardLocked: Boolean): Boolean = !isKeyguardLocked

/** Category-only reason a direct launch was suppressed; logged, never user-facing. */
fun fsiLaunchSuppressionReason(isLocked: Boolean, isScreenOff: Boolean): String = when {
    isLocked && isScreenOff -> "locked_screen_off"
    isLocked -> "locked"
    isScreenOff -> "screen_off"
    else -> "none"
}

fun canUseFullScreenIntentCompat(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
    // The SDK_INT block keeps the API-34 call lint- and runtime-safe; sdkInt drives the decision.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return shouldSetFullScreenIntent(sdkInt, nm.canUseFullScreenIntent())
    }
    return true
}
