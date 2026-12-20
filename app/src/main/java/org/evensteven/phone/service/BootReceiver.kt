package org.evensteven.phone.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.push.PushConfigHelper

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        runCatching {
            val app = EvenStevenApp.instance
            val cfg = app.settingsRepository.current
            val hasEnabledSip = app.sipAccountRepository.getAccounts().any { it.enabled }
            val hasEmbeddedTs = cfg.embeddedTailscaleEnabled
            val hasDirectPush = PushConfigHelper.isDirectPushEnabled(cfg.pushEnabled, cfg.pushMode)
            if (cfg.autoStartSipOnBoot && (hasEnabledSip || hasEmbeddedTs || hasDirectPush)) {
                app.callCoordinator.onSipLog("Boot auto-start triggered ($action)")
                if (!SipForegroundService.start(context)) {
                    Log.w(TAG, "fgs_start_denied state=boot")
                }
            }
        }
    }

    companion object {
        private const val TAG = "BootReceiver"

        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
    }
}
