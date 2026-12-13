package org.evensteven.phone.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.push.PushMode

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        runCatching {
            val app = EvenStevenApp.instance
            val cfg = app.settingsRepository.current
            val hasEnabledSip = app.sipAccountRepository.getAccounts().any { it.enabled }
            val hasEmbeddedTs = cfg.embeddedTailscaleEnabled
            val hasDirectPush = cfg.pushEnabled && cfg.pushMode == PushMode.DIRECT_NTFY
            if (cfg.autoStartSipOnBoot && (hasEnabledSip || hasEmbeddedTs || hasDirectPush)) {
                app.callCoordinator.onSipLog("Boot auto-start triggered ($action)")
                SipForegroundService.start(context)
            }
        }
    }

    companion object {
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
    }
}
