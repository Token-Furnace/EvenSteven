package org.evensteven.phone.voicemail

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.evensteven.phone.sms.CarrierDataSmsGate
import org.evensteven.voicemail.omtp.parseCarrierText

/**
 * Second way in for the carrier's voicemail texts: data texts to the voicemail port that Android's
 * voicemail filter did not take. Disabled in the manifest until the user turns visual voicemail on.
 */
class CarrierDataTextReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        VvmRawCapture.text(context, "data", intent)
        val voicemail = VisualVoicemail.get(context)
        val received = CarrierDataSmsGate.read(intent, voicemail.store.state.value.subscriptionId) ?: return
        val text = parseCarrierText(received.body)
        Log.i("EsVoicemail", "data text: voicemail form=${text != null} from carrier number=${voicemail.isCarrierNumber(received.sender)}")
        val pending = goAsync()
        when {
            text != null && voicemail.isCarrierNumber(received.sender) ->
                voicemail.onCarrierText(text.event, text.fields, pending::finish, received.subscriptionId)
            // Another notice on the voicemail port: worth a look at the mailbox, nothing more.
            else -> voicemail.onMailboxNotice(pending::finish)
        }
    }
}
