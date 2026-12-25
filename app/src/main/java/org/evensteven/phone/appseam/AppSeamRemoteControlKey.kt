package org.evensteven.phone.appseam

import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.ui.seam.RemoteControlKeySeam

/**
 * App-side impl of the remote-control key seam (#20 slice 6): single op
 * listKeys().size, runCatching kept inside the impl (slice-3
 * RemoteControlKillSwitch precedent).
 */
object AppSeamRemoteControlKey : RemoteControlKeySeam {
    override fun pairedKeyCount(): Int =
        runCatching { EvenStevenApp.instance.remoteControlKeyStore.listKeys().size }.getOrDefault(0)
}
