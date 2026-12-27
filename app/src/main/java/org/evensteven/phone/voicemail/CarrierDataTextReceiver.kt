package org.evensteven.phone.voicemail

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import org.evensteven.voicemail.omtp.parseCarrierText

/**
 * Second way in for the carrier's voicemail texts: data texts to the voicemail port that Android's
 * voicemail filter did not take. Disabled in the manifest until the user turns visual voicemail on.
 */
class CarrierDataTextReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.DATA_SMS_RECEIVED_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent).orEmpty().filterNotNull()
        val sender = parts.firstOrNull()?.originatingAddress ?: return
        val body = parts.mapNotNull { it.userData }.fold(ByteArray(0), ByteArray::plus).decodeToString()
        val text = parseCarrierText(body)
        val voicemail = VisualVoicemail.get(context)
        Log.i("EsVoicemail", "data text: voicemail form=${text != null} from carrier number=${voicemail.isCarrierNumber(sender)}")
        val pending = goAsync()
        when {
            text != null && voicemail.isCarrierNumber(sender) ->
                voicemail.onCarrierText(text.event, text.fields, pending::finish)
            // Another notice on the voicemail port: worth a look at the mailbox, nothing more.
            else -> voicemail.onMailboxNotice(pending::finish)
        }
    }
}
