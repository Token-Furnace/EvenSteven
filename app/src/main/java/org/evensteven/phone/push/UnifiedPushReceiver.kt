package org.evensteven.phone.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.evensteven.phone.EvenStevenApp

/**
 * Receives standard UnifiedPush broadcasts from any installed distributor (ntfy, Sunup, NextPush, etc.)
 * and wakes EvenSteven's SIP stack without Google Play Services / Firebase.
 *
 * Pure routing lives in `:feature-push` ([UnifiedPushReceiverRouter]); this
 * class only extracts intent extras and hands them to the registered
 * [PushHost]. The host is registered by [EvenStevenApp] for the process
 * lifetime, so a broadcast arriving before app startup is ignored instead of
 * crashing.
 */
class UnifiedPushReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = runCatching { EvenStevenApp.instance }.getOrNull() ?: return
        UnifiedPushReceiverRouter.route(
            action = action,
            token = intent.getStringExtra(UnifiedPushProtocol.EXTRA_TOKEN).orEmpty(),
            endpoint = intent.getStringExtra(UnifiedPushProtocol.EXTRA_ENDPOINT),
            bytes = intent.getByteArrayExtra(UnifiedPushProtocol.EXTRA_BYTES_MESSAGE),
            message = intent.getStringExtra(UnifiedPushProtocol.EXTRA_MESSAGE),
            expectedToken = { app.settingsRepository.getOrCreatePushToken() },
            host = PushHostRegistry.current(),
        )
    }
}
