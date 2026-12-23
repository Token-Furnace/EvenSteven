package org.evensteven.phone.ui.seam

import android.content.Context

/**
 * Starts the SIP foreground service on demand (#20 service-package seam).
 * Screens receive this as an injected parameter from the composition root so
 * the app-only service package stays behind the boundary.
 */
interface ForegroundServiceStarter {
    fun startSipForegroundService(context: Context): Boolean
}
