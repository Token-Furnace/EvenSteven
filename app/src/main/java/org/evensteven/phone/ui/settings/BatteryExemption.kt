package org.evensteven.phone.ui.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/** Where a battery-exemption tap should land. */
enum class BatteryExemptionTarget {
    /** Direct system dialog (ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS). */
    DIRECT_DIALOG,

    /** General battery-optimization list (ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS). */
    GENERAL_LIST,

    /** App details page (always resolvable). */
    APP_DETAILS,
}

/**
 * Pure choice of battery-exemption route. The direct dialog is offered only
 * when the REQUEST_IGNORE_BATTERY_OPTIMIZATIONS permission is declared in
 * the installed manifest (a build may remove it) and an activity resolves
 * it; otherwise the general list; otherwise the app details page.
 *
 * Why this exists (RFC 3261 section 10): an incoming SIP call needs the
 * registration to stay reachable between REGISTER refreshes; in Doze,
 * battery optimization can defer network/incoming handling, so the user
 * may be exempted from optimization after confirming in the system dialog.
 */
object BatteryExemptionPolicy {
    fun choose(
        hasDeclaredPermission: Boolean,
        directResolvable: Boolean,
        listResolvable: Boolean,
    ): BatteryExemptionTarget = when {
        hasDeclaredPermission && directResolvable -> BatteryExemptionTarget.DIRECT_DIALOG
        listResolvable -> BatteryExemptionTarget.GENERAL_LIST
        else -> BatteryExemptionTarget.APP_DETAILS
    }

    /**
     * Whether to ask after an editor save: only when the save succeeded and
     * first made a line enabled. A refused save must not use up the one question.
     */
    fun shouldAsk(
        saved: Boolean,
        enabled: Boolean,
        wasEnabled: Boolean,
        exempt: Boolean,
        asked: Boolean,
    ): Boolean = saved && enabled && !wasEnabled && !exempt && !asked
}

/** Android-backed battery-exemption facts and intent launching. */
object BatteryExemption {

    fun isExempt(context: Context): Boolean = runCatching {
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        power.isIgnoringBatteryOptimizations(context.packageName)
    }.getOrDefault(false)

    fun hasDeclaredPermission(context: Context): Boolean = runCatching {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        }
        info.requestedPermissions?.contains(
            Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        ) == true
    }.getOrDefault(false)

    fun isSamsung(): Boolean = Build.MANUFACTURER.equals("Samsung", ignoreCase = true)

    fun target(context: Context): BatteryExemptionTarget = BatteryExemptionPolicy.choose(
        hasDeclaredPermission = hasDeclaredPermission(context),
        directResolvable = resolves(context, directIntent(context)),
        listResolvable = resolves(context, listIntent()),
    )

    fun open(context: Context) {
        val chain = when (target(context)) {
            BatteryExemptionTarget.DIRECT_DIALOG ->
                listOf(directIntent(context), listIntent(), appDetailsIntent(context))
            BatteryExemptionTarget.GENERAL_LIST ->
                listOf(listIntent(), appDetailsIntent(context))
            BatteryExemptionTarget.APP_DETAILS ->
                listOf(appDetailsIntent(context))
        }
        for (intent in chain) {
            if (intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                org.evensteven.phone.ui.MicGrantLeaveWatch.arm()
            }
            if (runCatching { context.startActivity(intent) }.isSuccess) return
        }
    }

    private fun resolves(context: Context, intent: Intent): Boolean = runCatching {
        val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.queryIntentActivities(intent, 0)
        }
        matches.isNotEmpty()
    }.getOrDefault(false)

    private fun directIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }

    private fun listIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    private fun appDetailsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        )
}
