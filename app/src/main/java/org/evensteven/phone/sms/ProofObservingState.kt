package org.evensteven.phone.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.provider.Telephony

/** Mutable observing state for [ProofCarrierSmsHistorySupport.startObserving]. */
internal class ProofObservingState(
    val context: Context,
    val onChange: () -> Unit,
    var closed: Boolean = false,
    var observerRegistered: Boolean = false,
) {
    var watcher: BroadcastReceiver? = null

    fun detachObserver(observer: android.database.ContentObserver) {
        if (!observerRegistered) return
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
        observerRegistered = false
    }

    fun markRegistered() { observerRegistered = true }

    fun registerObservers(observer: android.database.ContentObserver) {
        if (closed || observerRegistered) return
        context.contentResolver.registerContentObserver(android.provider.Telephony.Sms.CONTENT_URI, true, observer)
        context.contentResolver.registerContentObserver(android.provider.Telephony.Mms.CONTENT_URI, true, observer)
        context.contentResolver.registerContentObserver(android.net.Uri.parse("content://mms-sms/"), true, observer)
        observerRegistered = true
    }

    fun armRegainWatcher(register: () -> Unit) {
        if (closed || watcher != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receivedContext: android.content.Context?, intent: Intent?) {
                if (intent?.action != Telephony.Sms.Intents.ACTION_DEFAULT_SMS_PACKAGE_CHANGED) return
                val heldNow = runCatching { org.evensteven.phone.sms.AndroidSmsRoleGate(context).isSmsRoleHeld() }.getOrDefault(false)
                if (heldNow) {
                    if (watcher != null && !closed) {
                        runCatching { context.unregisterReceiver(watcher) }
                        watcher = null
                    }
                    register()
                }
                // #1509 role gain or loss while the list is open: reload either way.
                onChange()
            }
        }
        watcher = receiver
        runCatching {
            ContextCompat.registerReceiver(
                context, receiver,
                IntentFilter(Telephony.Sms.Intents.ACTION_DEFAULT_SMS_PACKAGE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.onFailure { watcher = null }
    }

    fun close(observer: android.database.ContentObserver) {
        closed = true
        watcher?.let { runCatching { context.unregisterReceiver(it) } }
        watcher = null
        if (observerRegistered) {
            runCatching { context.contentResolver.unregisterContentObserver(observer) }
            observerRegistered = false
        }
    }
}
