package org.evensteven.phone.ui.seam

import android.content.Context

/**
 * #489 W4/W6 kill-switch seam: settings opt-in arms the W1 listener
 * (marker file = SFS keep-alive) and starts the loopback server; opt-out
 * deletes the marker so keep-alive stops. Failures stay inside the impl so
 * screen rewiring is a plain call.
 */
interface RemoteControlKillSwitch {
    fun optIn(context: Context)
    fun optOut()
}
