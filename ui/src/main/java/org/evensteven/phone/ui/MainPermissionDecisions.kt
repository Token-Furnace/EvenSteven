package org.evensteven.phone.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings

object MainPermissionDecisions {

    /**
     * #981: true when a permission request came back denied without Android
     * showing a dialog (no rationale before or after), so only App info can
     * still grant it.
     */
    fun shouldOpenAppInfo(
        denied: Set<String>,
        rationaleBefore: Set<String>,
        rationaleAfter: Set<String>
    ): Boolean = denied.isNotEmpty() &&
        denied.none { it in rationaleBefore || it in rationaleAfter }
    fun startupPermissions(sdkInt: Int): List<String> = buildList {
        // #1105: RECORD_AUDIO is deliberately NOT asked at startup any more —
        // opening any screen (a conversation included) must never prompt for
        // the microphone. It is asked at first need (call placement) via
        // needsMicrophonePermissionForCall. Every other startup permission,
        // its order and the #982 once-per-task ask stay unchanged.
        // Play submission: READ_CONTACTS is NOT asked at startup any more
        // either — no contacts question before any consent. It is asked after
        // the user Agrees to the calls explanation (roleConsentGate agree path
        // and the held-role explain path), only when still missing.
        add(Manifest.permission.READ_PHONE_STATE)
        add(Manifest.permission.CALL_PHONE)
        add(Manifest.permission.ANSWER_PHONE_CALLS)
        if (sdkInt >= 33) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (sdkInt >= 31) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    fun missingPermissions(requested: List<String>, granted: Set<String>): List<String> =
        requested.filterNot { it in granted }

    fun callLogPermissionsToRequestAfterDefaultDialer(
        isDefaultDialer: Boolean,
        granted: Set<String>
    ): List<String> {
        if (!isDefaultDialer) return emptyList()
        return missingPermissions(
            requested = listOf(
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.WRITE_CALL_LOG
            ),
            granted = granted
        )
    }

    fun contactsTabPermissions(): List<String> = listOf(
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.CALL_PHONE
    )

    fun canShowContactsContent(hasContacts: Boolean, hasPhone: Boolean): Boolean =
        hasContacts && hasPhone

    fun shouldLoadDeviceContacts(hasContacts: Boolean): Boolean = hasContacts

    fun needsCameraPermissionForCall(withVideo: Boolean, hasCamera: Boolean): Boolean =
        withVideo && !hasCamera

    /**
     * #1105: the microphone is a first-need permission. True when placing a
     * call requires asking for RECORD_AUDIO first: it is missing and the dial
     * is not an emergency one (never delay an emergency dial with a prompt).
     * Emergency dials and granted microphones place directly.
     */
    fun needsMicrophonePermissionForCall(hasMic: Boolean, emergencyDial: Boolean = false): Boolean =
        !hasMic && !emergencyDial

    fun shouldStartSipForegroundService(
        hasEnabledSip: Boolean,
        embeddedTsEnabled: Boolean
    ): Boolean = hasEnabledSip || embeddedTsEnabled

    /**
     * True when Android's POST_NOTIFICATIONS permission has to be granted. It
     * exists from API 33; on Android 11 and 12 checkSelfPermission answers
     * "denied" for it although the user has nothing to grant.
     */
    fun notificationPermissionMissing(sdkInt: Int, granted: Boolean): Boolean =
        sdkInt >= 33 && !granted

    /**
     * #1402: true when this app may post notifications. Both signals count
     * (repo convention, AndroidSmsDeliveryRuntime): the runtime permission
     * (API 33 and newer) and the app-level switch; true when the checks are
     * unavailable.
     */
    fun areNotificationsEnabled(context: Context): Boolean {
        val granted = runCatching {
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
        }.getOrDefault(android.content.pm.PackageManager.PERMISSION_GRANTED) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (notificationPermissionMissing(android.os.Build.VERSION.SDK_INT, granted)) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return true
        return runCatching { nm.areNotificationsEnabled() }.getOrDefault(true)
    }

    /** #1402: open this app's notification settings so the user can turn notifications on. */
    fun openNotificationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { intent.resolveActivity(context.packageManager) }.getOrNull() != null) {
            runCatching { context.startActivity(intent) }
        } else {
            // An Allow button must never do nothing (#981): App info always opens.
            val appInfo = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.fromParts("package", context.packageName, null)
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(appInfo) }
        }
    }
}
