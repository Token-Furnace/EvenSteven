package org.evensteven.phone.sms.eligibility

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import org.evensteven.phone.sms.AndroidSmsRoleGate

internal object SmsRejectedLogic {
    /** result 5 (duplicate) stays quiet; anything else with the role alerts. */
    fun shouldAlert(action: String?, roleHeld: Boolean, resultCode: Int = -1): Boolean =
        roleHeld &&
            resultCode != Telephony.Sms.Intents.RESULT_SMS_DUPLICATED &&
            (action == Telephony.Sms.Intents.SMS_REJECTED_ACTION ||
                action == Telephony.Sms.Intents.SIM_FULL_ACTION)
}

class SmsRejectedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val roleHeld = runCatching { AndroidSmsRoleGate(context).isSmsRoleHeld() }.getOrDefault(false)
        val resultCode = runCatching { intent.getIntExtra("result", -1) }.getOrDefault(-1)
        val action = intent.action
        if (!SmsRejectedLogic.shouldAlert(action, roleHeld, resultCode)) return
        runCatching {
            when {
                action == Telephony.Sms.Intents.SIM_FULL_ACTION -> SmsReceptionAlert.notifySimFull(context)
                resultCode == Telephony.Sms.Intents.RESULT_SMS_OUT_OF_MEMORY -> SmsReceptionAlert.notifyStorageFull(context)
                resultCode >= 0 -> SmsReceptionAlert.notifyNoReason(context, resultCode)
                else -> SmsReceptionAlert.notifyNoReasonNoCode(context)
            }
        }
        smsRoleLogger("SMS_REJECTED category=${action} result=${resultCode}")
    }
}
