package org.evensteven.phone.ui.seam

import android.content.Intent

/**
 * Resolves the notification action intent to its per-call target (#20
 * service-package seam). Screens receive this as an injected parameter
 * instead of the app-only Intent extension.
 */
interface NotificationTargetSeam {
    fun notificationTarget(intent: Intent): NotificationTarget?
}
