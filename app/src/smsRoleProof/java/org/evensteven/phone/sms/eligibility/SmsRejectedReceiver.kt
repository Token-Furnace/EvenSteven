package org.evensteven.phone.sms.eligibility

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import org.evensteven.phone.sms.AndroidSmsRoleGate

/**
 * Alerts the user when the platform rejects an incoming SMS (storage full /
 * SIM full / etc.). The flight recorder also observes this while recording;
 * this receiver exists so the user is told even when recording is off (AUDIT Q9).
 * Never logs message content or sender numbers.
 */
class SmsRejectedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Telephony.Sms.Intents.SMS_REJECTED_ACTION &&
            action != Telephony.Sms.Intents.SIM_FULL_ACTION
        ) return
        if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return
        // Alert the user: a text could not be received (storage/SIM full).
        SmsReceptionAlert.notifyReceiveFailed(context)
        smsRoleLogger("SMS_REJECTED category=$action")
    }
}
