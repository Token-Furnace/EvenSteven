package org.evensteven.phone.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.CallTransportType

internal data class NotificationTarget(val id: String, val transport: CallTransportType)

// PendingIntent matching ignores extras. Include the per-call id in the
// identity, mirroring cellularActionUri, so a stale notification for an
// older call can never act on the current one.
internal fun sipActionUri(id: String): String = "evensteven:sip/$id"

internal fun notificationTarget(id: String?, transport: String?, data: String?): NotificationTarget? {
    if (id.isNullOrBlank()) return null
    return when (transport) {
        CallTransportType.CELLULAR.name -> {
            if (data != org.evensteven.phone.telecom.cellularActionUri(id)) return null
            NotificationTarget(id, CallTransportType.CELLULAR)
        }
        CallTransportType.SIP.name -> {
            if (data != sipActionUri(id)) return null
            NotificationTarget(id, CallTransportType.SIP)
        }
        else -> null
    }
}

internal fun Intent.notificationTarget(): NotificationTarget? = notificationTarget(
    getStringExtra(CallActionReceiver.EXTRA_CALL_ID),
    getStringExtra(CallActionReceiver.EXTRA_TRANSPORT),
    dataString,
)

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val (callId, transport) = intent.notificationTarget() ?: return
        val coordinator = EvenStevenApp.instance.callCoordinator
        when (intent.action) {
            ACTION_ANSWER -> coordinator.answerCurrentOrById(callId, transport)
            ACTION_ANSWER_WITH_VIDEO -> coordinator.answerCurrentOrById(callId, transport, withVideo = true)
            ACTION_DECLINE -> coordinator.declineCurrentOrById(callId, transport)
            ACTION_HANGUP -> coordinator.hangupCurrentOrById(callId, transport)
        }
    }

    companion object {
        const val ACTION_ANSWER = "org.evensteven.phone.ACTION_ANSWER"
        const val ACTION_ANSWER_WITH_VIDEO = "org.evensteven.phone.ACTION_ANSWER_WITH_VIDEO"
        const val ACTION_DECLINE = "org.evensteven.phone.ACTION_DECLINE"
        const val ACTION_HANGUP = "org.evensteven.phone.ACTION_HANGUP"
        const val EXTRA_CALL_ID = "extra_call_id"
        const val EXTRA_TRANSPORT = "extra_transport"
    }
}
