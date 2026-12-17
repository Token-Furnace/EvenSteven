package org.evensteven.phone.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.evensteven.phone.EvenStevenApp
import java.nio.charset.StandardCharsets

/**
 * Receives standard UnifiedPush broadcasts from any installed distributor (ntfy, Sunup, NextPush, etc.)
 * and wakes EvenSteven's SIP stack without Google Play Services / Firebase.
 */
class UnifiedPushReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = runCatching { EvenStevenApp.instance }.getOrNull() ?: return
        val token = intent.getStringExtra(UnifiedPushProtocol.EXTRA_TOKEN).orEmpty()

        when (action) {
            UnifiedPushProtocol.ACTION_NEW_ENDPOINT -> {
                val endpoint = intent.getStringExtra(UnifiedPushProtocol.EXTRA_ENDPOINT).orEmpty().trim()
                if (endpoint.isNotEmpty()) {
                    app.pushNotificationManager.onUnifiedPushNewEndpoint(token, endpoint)
                }
            }

            UnifiedPushProtocol.ACTION_REGISTRATION_FAILED -> {
                app.pushNotificationManager.onUnifiedPushRegistrationFailed(token)
            }

            UnifiedPushProtocol.ACTION_UNREGISTERED -> {
                app.pushNotificationManager.onUnifiedPushUnregistered(token)
            }

            UnifiedPushProtocol.ACTION_MESSAGE -> {
                val bytes = intent.getByteArrayExtra(UnifiedPushProtocol.EXTRA_BYTES_MESSAGE)
                val payload = when {
                    bytes != null && bytes.isNotEmpty() -> bytes
                    else -> intent.getStringExtra(UnifiedPushProtocol.EXTRA_MESSAGE).orEmpty().toByteArray(StandardCharsets.UTF_8)
                }
                when (PushWakeDecision.decide(action = action)) {
                    PushWakeDecision.WAKE_CALL,
                    PushWakeDecision.WAKE_MESSAGE -> app.pushNotificationManager.handleUnifiedPushMessage(payload)

                    PushWakeDecision.IGNORE -> Unit
                }
            }
        }
    }
}
