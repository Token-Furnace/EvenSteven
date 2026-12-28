package org.evensteven.phone.telecom

import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.util.Log
import org.evensteven.phone.EvenStevenApp

/**
 * Android Telecom InCallService for GSM / VoLTE / VoWiFi / CDMA calls.
 * Delegates strictly to CellularCallManager which filters out self-managed SIP calls.
 * #1178 exception: Telecom's service-wide mute-state echo (onMuteStateChanged,
 * API 34+) is forwarded through the same manager so the SIP per-connection ack
 * registry learns Telecom muted=true; call filtering itself is untouched.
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

    /**
     * #1178: Telecom's mute-state echo on this bound InCallService (API 34+).
     * The base default is an empty no-op and Telecom never reaches our SIP ack
     * tracking without this override (the #599 reverse push's muted=true was
     * never acked). Mirrors onCallAudioStateChanged: delegate to the manager,
     * which stale-binding-guards before forwarding: the true-echo into the SIP
     * per-connection ack registry, and a service-wide true->false transition
     * into the SIP genuine-unmute origin marker (#1178 artefact gate). Plain
     * false re-deliveries without a transition stay artefacts; nothing else
     * to ack here.
     */
    override fun onMuteStateChanged(muted: Boolean) {
        manager.onMuteStateChanged(this, muted)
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
