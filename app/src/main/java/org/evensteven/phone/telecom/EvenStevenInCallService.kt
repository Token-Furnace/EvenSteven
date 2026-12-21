package org.evensteven.phone.telecom

import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.util.Log
import org.evensteven.phone.EvenStevenApp

/**
 * Android Telecom InCallService for GSM / VoLTE / VoWiFi / CDMA calls.
 * Delegates strictly to CellularCallManager which filters out self-managed SIP calls.
 */
class EvenStevenInCallService : InCallService() {

    private val manager get() = EvenStevenApp.instance.cellularCallManager

    override fun onCreate() {
        super.onCreate()
        manager.binding.attach(this)
        Log.w(TAG, "onCreate: attached")
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        manager.onCallAdded(this, call)
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        manager.onCallRemoved(this, call)
    }

    /** #844: user/system silenced the ringer - stop the app-owned ring too. */
    override fun onSilenceRinger() {
        super.onSilenceRinger()
        manager.onSilenceRingerRequested()
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onCallAudioStateChanged(audioState: CallAudioState?) {
        super.onCallAudioStateChanged(audioState)
        if (audioState != null) {
            manager.onAudioStateChanged(this, audioState)
        }
    }

    override fun onDestroy() {
        Log.w(TAG, "onDestroy: detaching")
        manager.binding.detach(this)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "EvenStevenInCallService"
    }
}
