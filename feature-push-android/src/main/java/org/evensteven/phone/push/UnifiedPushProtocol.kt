package org.evensteven.phone.push

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * Pure zero-dependency implementation of the UnifiedPush Android Distributor/Connector protocol
 * (compatible with ntfy, Sunup, NextPush, Prism, and any standard UnifiedPush v1/v2/v3 distributor).
 */
object UnifiedPushProtocol {

    // Wire constants live in :feature-push (#19 slice 2); aliased here so
    // existing UnifiedPushProtocol.* callers are unchanged.
    const val ACTION_REGISTER = UnifiedPushConstants.ACTION_REGISTER
    const val ACTION_UNREGISTER = UnifiedPushConstants.ACTION_UNREGISTER

    const val ACTION_NEW_ENDPOINT = UnifiedPushConstants.ACTION_NEW_ENDPOINT
    const val ACTION_REGISTRATION_FAILED = UnifiedPushConstants.ACTION_REGISTRATION_FAILED
    const val ACTION_UNREGISTERED = UnifiedPushConstants.ACTION_UNREGISTERED
    const val ACTION_MESSAGE = UnifiedPushConstants.ACTION_MESSAGE

    const val EXTRA_APPLICATION = UnifiedPushConstants.EXTRA_APPLICATION
    const val EXTRA_TOKEN = UnifiedPushConstants.EXTRA_TOKEN
    const val EXTRA_ENDPOINT = UnifiedPushConstants.EXTRA_ENDPOINT
    const val EXTRA_MESSAGE = UnifiedPushConstants.EXTRA_MESSAGE
    const val EXTRA_BYTES_MESSAGE = UnifiedPushConstants.EXTRA_BYTES_MESSAGE
    const val EXTRA_PI = UnifiedPushConstants.EXTRA_PI
    const val EXTRA_FEATURES = UnifiedPushConstants.EXTRA_FEATURES
    const val EXTRA_MESSAGE_FOR_DISTRIB = UnifiedPushConstants.EXTRA_MESSAGE_FOR_DISTRIB

    fun discoverDistributors(context: Context): List<PushDistributorInfo> {
        val pm = context.packageManager
        val intent = Intent(ACTION_REGISTER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryBroadcastReceivers(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryBroadcastReceivers(intent, 0)
        }
        return selectDistributors(
            resolved.mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                val label = runCatching {
                    val appInfo = pm.getApplicationInfo(pkg, 0)
                    pm.getApplicationLabel(appInfo).toString()
                }.getOrDefault(pkg)
                PushDistributorInfo(packageName = pkg, label = label)
            },
            ownPackageName = context.packageName,
        )
    }

    fun sendRegister(context: Context, distributorPackage: String, token: String) {
        if (!shouldSendBroadcast(distributorPackage, token)) return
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
        if (!shouldSendBroadcast(distributorPackage, token)) return
        val broadcast = Intent(ACTION_UNREGISTER).apply {
            setPackage(distributorPackage)
            putExtra(EXTRA_TOKEN, token)
        }
        runCatching { context.sendBroadcast(broadcast) }
    }
}

/**
 * Pure tail of [UnifiedPushProtocol.discoverDistributors]: drops this app's
 * own package, keeps the first entry per package, and sorts by lower-cased
 * label. Extracted verbatim from `discoverDistributors` so the selection
 * logic is JVM-testable without a PackageManager; the Android query and
 * label lookup stay in the caller. (The label lookup now also runs for the
 * own package before it is filtered out here; it is discarded unused and
 * already runCatching-guarded, so the result is unchanged.)
 */
internal fun selectDistributors(
    candidates: List<PushDistributorInfo>,
    ownPackageName: String,
): List<PushDistributorInfo> = candidates
    .filter { it.packageName != ownPackageName }
    .distinctBy { it.packageName }
    .sortedBy { it.label.lowercase() }

/**
 * Whether a REGISTER/UNREGISTER broadcast should be sent at all: both the
 * distributor package and the token must be non-blank. Extracted verbatim
 * from the identical guards in `sendRegister`/`sendUnregister` so the
 * no-send cases are JVM-testable without a Context/PendingIntent.
 */
internal fun shouldSendBroadcast(distributorPackage: String, token: String): Boolean =
    distributorPackage.isNotBlank() && token.isNotBlank()
