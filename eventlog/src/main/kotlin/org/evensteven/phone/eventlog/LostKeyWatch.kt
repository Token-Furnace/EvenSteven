package org.evensteven.phone.eventlog

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings

/**
 * Before API 31 the Android Keystore answers null both for a key that is gone and for a
 * temporary error. Steve's #851 decision of 22 December 2026: the user can always retry, and
 * only a key that is still missing after the phone was restarted counts as lost. The boot
 * count of the first failure is stored until the key is found.
 */
class LostKeyWatch internal constructor(
    private val firstFailure: () -> Int,
    private val setFirstFailure: (Int) -> Unit,
    private val bootCount: () -> Int,
) {
    constructor(context: Context, prefs: SharedPreferences, name: String) : this(
        firstFailure = { prefs.getInt(name, UNKNOWN) },
        setFirstFailure = {
            if (prefs.getInt(name, UNKNOWN) != it) prefs.edit().putInt(name, it).commit()
        },
        bootCount = { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, UNKNOWN) },
    )

    /** True when the last lookup failed and the first failure was before the last phone restart. */
    @Volatile
    var isLost = false
        private set

    fun missing() {
        val now = bootCount()
        val first = firstFailure()
        if (first == UNKNOWN) setFirstFailure(now)
        // An unknown count never proves a restart.
        isLost = first != UNKNOWN && now != UNKNOWN && first != now
    }

    fun found() {
        isLost = false
        setFirstFailure(UNKNOWN)
    }

    companion object {
        const val UNKNOWN = -1
    }
}
