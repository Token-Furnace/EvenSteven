package org.evensteven.phone.simcap

/**
 * Optional step 4: with WRITE_SECURE_SETTINGS (granted once via `pm grant` from
 * a shell) the app may flip Settings.Global.adb_wifi_enabled back on. Pure
 * decision so it is unit-testable; the Android write lives in [SimCaptionRuntime].
 *
 * Android 17 may route the write through MANAGE_DEBUGGING instead (third-party
 * claim, UNVERIFIED at AOSP level), so a write that does not stick is
 * reported as [Decision.WriteIgnored], never assumed.
 */
object WirelessDebugKeeper {
    enum class Decision { NOTHING_TO_DO, ENABLE, NEED_USER, WRITE_IGNORED }

    fun decide(featureOn: Boolean, wirelessDebugOn: Boolean, canWriteSecure: Boolean, wifiConnected: Boolean): Decision = when {
        !featureOn || wirelessDebugOn -> Decision.NOTHING_TO_DO
        !wifiConnected -> Decision.NEED_USER   // adbd refuses wireless debugging off a trusted Wi-Fi
        canWriteSecure -> Decision.ENABLE
        else -> Decision.NEED_USER
    }

    /** After a write, verify it stuck. */
    fun verify(valueAfterWrite: Int): Decision = if (valueAfterWrite == 1) Decision.NOTHING_TO_DO else Decision.WRITE_IGNORED
}
