package org.evensteven.phone.voicemail

import android.telecom.PhoneAccountHandle
import android.telephony.TelephonyManager
import android.telephony.VisualVoicemailService
import android.telephony.VisualVoicemailSms
import android.util.Log

/**
 * Receives the carrier's voicemail texts from Android. Bound by the phone process only while
 * EvenSteven is the default phone app, and disabled in the manifest until the user turns visual
 * voicemail on.
 */
class CarrierVoicemailService : VisualVoicemailService() {
    private val voicemail get() = VisualVoicemail.get(this)

    /** The SIM is in service: set the filter again, since Android may have dropped it. */
    override fun onCellServiceConnected(task: VisualVoicemailTask, phoneAccountHandle: PhoneAccountHandle) {
        if (isOurs(phoneAccountHandle)) voicemail.restoreFilter()
        task.finish()
    }

    override fun onSmsReceived(task: VisualVoicemailTask, sms: VisualVoicemailSms) {
        if (!isOurs(sms.phoneAccountHandle)) return task.finish()
        val fields = sms.fields
        voicemail.onCarrierText(
            event = sms.prefix,
            fields = fields?.keySet().orEmpty().mapNotNull { key -> fields.getString(key)?.let { key to it } }.toMap(),
            done = task::finish,
        )
    }

    override fun onSimRemoved(task: VisualVoicemailTask, phoneAccountHandle: PhoneAccountHandle) {
        // The removed SIM can no longer be looked up, so check that ours is really gone.
        if (voicemail.supportedSim()?.first != voicemail.store.state.value.subscriptionId) {
            Log.i("EsVoicemail", "SIM removed, login and messages deleted")
            voicemail.forget(voicemail.store.state.value.subscriptionId)
        }
        task.finish()
    }

    override fun onStopped(task: VisualVoicemailTask) = Unit

    private fun isOurs(handle: PhoneAccountHandle): Boolean {
        val subId = getSystemService(TelephonyManager::class.java).getSubscriptionId(handle)
        return subId == voicemail.store.state.value.subscriptionId
    }
}
