package org.evensteven.phone.service

import android.app.NotificationManager
import android.content.Context
import android.os.Build

// Shared by SipForegroundService and CellularCallManager (which already depends on this
// package): a standalone file avoids coupling cellular to the foreground service, and the
// pure decision below stays testable with plain JUnit (no Android service class loading).

/** Pure decision: FSI usability is platform-gated only from API 34 (UPSIDE_DOWN_CAKE). */
fun shouldSetFullScreenIntent(sdkInt: Int, canUseFullScreenIntentRaw: Boolean): Boolean =
    sdkInt < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || canUseFullScreenIntentRaw

fun canUseFullScreenIntentCompat(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
    // The SDK_INT block keeps the API-34 call lint- and runtime-safe; sdkInt drives the decision.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return shouldSetFullScreenIntent(sdkInt, nm.canUseFullScreenIntent())
    }
    return true
}
