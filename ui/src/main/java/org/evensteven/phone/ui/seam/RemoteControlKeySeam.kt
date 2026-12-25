package org.evensteven.phone.ui.seam

/**
 * #20 slice 6 settings-family seam: the paired remote-control key count the
 * settings sheet shows. Single op listKeys().size, runCatching kept inside the
 * app-side impl (slice-3 RemoteControlKillSwitch precedent). App-side impl
 * reads EvenStevenApp.instance.remoteControlKeyStore inside the impl; :ui
 * stays free of app couplings.
 */
interface RemoteControlKeySeam {
    fun pairedKeyCount(): Int
}
