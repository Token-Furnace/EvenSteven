package org.evensteven.phone.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.CallTransportType

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val callId = intent.getStringExtra(EXTRA_CALL_ID)
        val transport = intent.getStringExtra(EXTRA_TRANSPORT)?.let {
            runCatching { CallTransportType.valueOf(it) }.getOrNull()
        }
        val coordinator = EvenStevenApp.instance.callCoordinator
        when (intent.action) {
            ACTION_ANSWER -> coordinator.answerCurrentOrById(callId, transport)
            ACTION_DECLINE -> coordinator.declineCurrentOrById(callId, transport)
            ACTION_HANGUP -> coordinator.hangupCurrentOrById(callId, transport)
        }
    }

    companion object {
        const val ACTION_ANSWER = "org.evensteven.phone.ACTION_ANSWER"
        const val ACTION_DECLINE = "org.evensteven.phone.ACTION_DECLINE"
        const val ACTION_HANGUP = "org.evensteven.phone.ACTION_HANGUP"
        const val EXTRA_CALL_ID = "extra_call_id"
        const val EXTRA_TRANSPORT = "extra_transport"
    }
}
