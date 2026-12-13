package org.evensteven.phone.push

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * Pure zero-dependency implementation of the UnifiedPush Android Distributor/Connector protocol
 * (compatible with ntfy, Sunup, NextPush, MollySocket, and any standard UnifiedPush v1/v2/v3 distributor).
 */
object UnifiedPushProtocol {

    const val ACTION_REGISTER = "org.unifiedpush.android.distributor.REGISTER"
    const val ACTION_UNREGISTER = "org.unifiedpush.android.distributor.UNREGISTER"

    const val ACTION_NEW_ENDPOINT = "org.unifiedpush.android.connector.NEW_ENDPOINT"
    const val ACTION_REGISTRATION_FAILED = "org.unifiedpush.android.connector.REGISTRATION_FAILED"
    const val ACTION_UNREGISTERED = "org.unifiedpush.android.connector.UNREGISTERED"
    const val ACTION_MESSAGE = "org.unifiedpush.android.connector.MESSAGE"

    const val EXTRA_APPLICATION = "application"
    const val EXTRA_TOKEN = "token"
    const val EXTRA_ENDPOINT = "endpoint"
    const val EXTRA_MESSAGE = "message"
    const val EXTRA_BYTES_MESSAGE = "bytesMessage"
    const val EXTRA_PI = "pi"
    const val EXTRA_FEATURES = "features"
    const val EXTRA_MESSAGE_FOR_DISTRIB = "message"

    fun discoverDistributors(context: Context): List<PushDistributorInfo> {
        val pm = context.packageManager
        val intent = Intent(ACTION_REGISTER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryBroadcastReceivers(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryBroadcastReceivers(intent, 0)
        }
        return resolved
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == context.packageName) return@mapNotNull null
                val label = runCatching {
                    val appInfo = pm.getApplicationInfo(pkg, 0)
                    pm.getApplicationLabel(appInfo).toString()
                }.getOrDefault(pkg)
                PushDistributorInfo(packageName = pkg, label = label)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    fun sendRegister(context: Context, distributorPackage: String, token: String) {
        if (distributorPackage.isBlank() || token.isBlank()) return
        val dummyIntent = Intent("org.evensteven.phone.UP_IDENTITY").setPackage(context.packageName)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val pi = PendingIntent.getBroadcast(context, 4201, dummyIntent, flags)

        val broadcast = Intent(ACTION_REGISTER).apply {
            setPackage(distributorPackage)
            putExtra(EXTRA_APPLICATION, context.packageName)
            putExtra(EXTRA_TOKEN, token)
            putExtra(EXTRA_PI, pi)
            putExtra(EXTRA_MESSAGE_FOR_DISTRIB, "EvenSteven SIP incoming call wake-up")
        }
        runCatching { context.sendBroadcast(broadcast) }
    }

    fun sendUnregister(context: Context, distributorPackage: String, token: String) {
        if (distributorPackage.isBlank() || token.isBlank()) return
        val broadcast = Intent(ACTION_UNREGISTER).apply {
            setPackage(distributorPackage)
            putExtra(EXTRA_TOKEN, token)
        }
        runCatching { context.sendBroadcast(broadcast) }
    }
}
