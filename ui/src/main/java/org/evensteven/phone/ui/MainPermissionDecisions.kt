package org.evensteven.phone.ui

import android.Manifest

object MainPermissionDecisions {
    // minSdk 33 (#851): POST_NOTIFICATIONS (33) and BLUETOOTH_CONNECT (31) are
    // always applicable, so the permission list no longer depends on sdkInt.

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
    fun startupPermissions(): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.READ_CONTACTS)
        add(Manifest.permission.READ_PHONE_STATE)
        add(Manifest.permission.CALL_PHONE)
        add(Manifest.permission.ANSWER_PHONE_CALLS)
        add(Manifest.permission.POST_NOTIFICATIONS)
        add(Manifest.permission.BLUETOOTH_CONNECT)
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

    fun shouldStartSipForegroundService(
        hasEnabledSip: Boolean,
        embeddedTsEnabled: Boolean
    ): Boolean = hasEnabledSip || embeddedTsEnabled
}
