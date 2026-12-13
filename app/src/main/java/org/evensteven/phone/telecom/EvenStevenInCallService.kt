package org.evensteven.phone.telecom

import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import org.evensteven.phone.EvenStevenApp

/**
 * Android Telecom InCallService for GSM / VoLTE / VoWiFi / CDMA calls.
 * Delegates strictly to CellularCallManager which filters out self-managed SIP calls.
 */
class EvenStevenInCallService : InCallService() {

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        EvenStevenApp.instance.cellularCallManager.onCallAdded(this, call)
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        EvenStevenApp.instance.cellularCallManager.onCallRemoved(call)
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onCallAudioStateChanged(audioState: CallAudioState?) {
        super.onCallAudioStateChanged(audioState)
        if (audioState != null) {
            EvenStevenApp.instance.cellularCallManager.onAudioStateChanged(audioState)
        }
    }

    override fun onDestroy() {
        EvenStevenApp.instance.cellularCallManager.onServiceDestroyed()
        super.onDestroy()
    }
}
