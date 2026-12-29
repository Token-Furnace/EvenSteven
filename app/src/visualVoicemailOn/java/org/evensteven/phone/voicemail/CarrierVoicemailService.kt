package org.evensteven.phone.voicemail

import android.annotation.SuppressLint
import android.telecom.PhoneAccountHandle
import android.telephony.SubscriptionManager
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
        VvmRawCapture.text(this, "filter prefix=${sms.prefix}", sms.messageBody)
        val receivedSubId = subscription(sms.phoneAccountHandle) ?: return task.finish()
        val fields = sms.fields
        voicemail.onCarrierText(
            event = sms.prefix,
            fields = fields?.keySet().orEmpty().mapNotNull { key -> fields.getString(key)?.let { key to it } }.toMap(),
            done = task::finish,
            receivedSubId = receivedSubId,
        )
    }

    @SuppressLint("MissingPermission")
    override fun onSimRemoved(task: VisualVoicemailTask, phoneAccountHandle: PhoneAccountHandle) {
        // Only a SIM list that was really read, and lacks ours, may delete anything.
        val present = runCatching {
            getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList
                ?.map { it.subscriptionId }
        }.getOrNull()
        if (simGone(present, voicemail.store.state.value.subscriptionId)) {
            Log.i("EsVoicemail", "SIM removed, login and messages deleted")
            voicemail.forget(voicemail.store.state.value.subscriptionId)
        }
        task.finish()
    }

    override fun onStopped(task: VisualVoicemailTask) = Unit

    private fun isOurs(handle: PhoneAccountHandle): Boolean =
        subscription(handle) == voicemail.store.state.value.subscriptionId

    private fun subscription(handle: PhoneAccountHandle?): Int? = handle?.let {
        runCatching { getSystemService(TelephonyManager::class.java).getSubscriptionId(it) }
            .getOrNull()?.takeIf { id -> id >= 0 }
    }
}

/**
 * Whether the saved login and messages belong to a SIM that is no longer there. [present] is the
 * list of active subscriptions, or null when it could not be read, which must never delete.
 */
internal fun simGone(present: List<Int>?, ours: Int): Boolean = present != null && ours !in present
