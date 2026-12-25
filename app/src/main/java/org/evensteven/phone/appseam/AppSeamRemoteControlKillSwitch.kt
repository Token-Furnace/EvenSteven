package org.evensteven.phone.appseam

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.rcseam.RcIntegration
import org.evensteven.phone.ui.seam.RemoteControlKillSwitch

/**
 * App-side impl of the remote-control kill-switch seam (#489 W4/W6).
 *
 * Delegates [RcIntegration] exactly as the settings screen did;
 * the runCatching pairs stay inside the members so screen rewiring is a
 * plain call. optOut has no Context parameter on the seam, so the marker
 * delete uses the app context (same filesDir the screen's context unwraps
 * to inside RcIntegration).
 */
object AppSeamRemoteControlKillSwitch : RemoteControlKillSwitch {

    override fun optIn(context: Context) {
        runCatching {
            RcIntegration.writeEnabledMarker(context)
            RcIntegration.startServer(context)
        }
    }

    override fun optOut() {
        runCatching {
            RcIntegration.enabledMarker(EvenStevenApp.instance.applicationContext).delete()
        }
    }
}
