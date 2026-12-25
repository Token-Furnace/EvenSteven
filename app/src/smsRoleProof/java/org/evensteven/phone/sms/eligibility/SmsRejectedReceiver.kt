package org.evensteven.phone.sms.eligibility

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import org.evensteven.phone.sms.AndroidSmsRoleGate

/**
 * Pure alert decision for [SmsRejectedReceiver], reachable from a plain JVM
 * unit test (no Robolectric in this repo). The platform broadcasts carry no
 * sender, text or reason extras (public API has none for these actions), so
 * the notice is generic and asks the sender to send again.
 */
internal object SmsRejectedLogic {
    /**
     * [resultCode] is the platform's "result" extra (RESULT_SMS_*): a duplicate
     * rejection means the text is already in the list, so it stays quiet like
     * main's refused-text policy for duplicates (#1141). -1 = no extra read.
     */
    fun shouldAlert(action: String?, roleHeld: Boolean, resultCode: Int = -1): Boolean =
        roleHeld &&
            resultCode != Telephony.Sms.Intents.RESULT_SMS_DUPLICATED &&
            (action == Telephony.Sms.Intents.SMS_REJECTED_ACTION ||
                action == Telephony.Sms.Intents.SIM_FULL_ACTION)
}

/**
 * Alerts the user when the platform rejects an incoming SMS (storage full /
 * SIM full / etc.). The flight recorder also observes this while recording;
 * this receiver exists so the user is told even when recording is off (AUDIT Q9).
 * Distinct from main's refused-text notice (#1141), which covers a text the
 * strict decoder refused after platform delivery — this covers a text the
 * platform never delivered. Never logs message content or sender numbers.
 * A failing notice or role check never crashes the receiver.
 */
class SmsRejectedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val roleHeld = runCatching { AndroidSmsRoleGate(context).isSmsRoleHeld() }.getOrDefault(false)
        val resultCode = runCatching { intent.getIntExtra("result", -1) }.getOrDefault(-1)
        if (!SmsRejectedLogic.shouldAlert(intent.action, roleHeld, resultCode)) return
        // Alert the user: a text could not be received (storage/SIM full).
        runCatching { SmsReceptionAlert.notifyReceiveFailed(context) }
        smsRoleLogger("SMS_REJECTED category=${intent.action}")
    }
}
