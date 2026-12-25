package org.evensteven.phone.rcseam

import androidx.compose.foundation.lazy.LazyListScope
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.ui.seam.RemoteControlKillSwitch
import org.evensteven.phone.ui.seam.RemoteControlSessionSeam

// #remote-removal Play stub: the remote-control settings row is hidden in
// Play builds (feature absent; a disabled switch invites reviewer questions).
// Lab builds compile the real row (src/remoteControlFull).
fun LazyListScope.rcSettingsRow(
    sessionSeam: RemoteControlSessionSeam,
    killSwitch: RemoteControlKillSwitch,
    app: EvenStevenApp,
) {
}
