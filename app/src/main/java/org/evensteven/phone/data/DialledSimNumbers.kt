package org.evensteven.phone.data

import android.content.Context
import org.evensteven.phone.screening.CountryPhoneReader
import org.evensteven.phone.screening.RecentlyDialled
import org.evensteven.phone.telecom.DefaultDialerHelper

/**
 * SIM numbers dialled after agreement when EvenSteven is the phone app but cannot read
 * Android's call history. Without them, strict screening would stop somebody the
 * user just called from calling back. Only number and time, kept for
 * [RecentlyDialled.WINDOW_MS], on this phone, not in the backup.
 */
object DialledSimNumbers {
    private const val PREFS = "dialled_sim_numbers"
    private const val MAX = 200

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun note(context: Context, number: String?, nowMs: Long = System.currentTimeMillis(), region: String? = null) {
        if (!RoleConsentStore.isAgreed(context, RoleConsent.CALLS)) return
        // With access, the call history itself answers the question.
        if (number.isNullOrBlank() || DefaultDialerHelper.hasCallLogAccess(context)) return
        // Only this private callback cache uses the identity. Old entries
        // stay untouched, and no later SIM can change a resolved country.
        val identity = region?.let { CountryPhoneReader.internationalDigits(number, it) }
            ?.let { "+$it" } ?: number
        save(context, keepDialled(read(context) + (identity to nowMs), nowMs, MAX))
    }

    fun recent(context: Context, nowMs: Long = System.currentTimeMillis()): List<String> {
        if (!RoleConsentStore.isAgreed(context, RoleConsent.CALLS)) return emptyList()
        return keepDialled(read(context), nowMs, MAX).keys.toList()
    }

    /** Deletes what is too old, and everything once the call history may be read. */
    fun tidy(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        phoneRoleHeld: Boolean = RoleConsentStore.isAgreed(context, RoleConsent.CALLS),
    ) {
        if (!phoneRoleHeld) {
            prefs(context).edit().clear().apply()
            return
        }
        val all = read(context)
        val keep = if (DefaultDialerHelper.hasCallLogAccess(context)) emptyMap() else keepDialled(all, nowMs, MAX)
        if (keep.size != all.size) save(context, keep)
    }

    private fun read(context: Context): Map<String, Long> =
        prefs(context).all.mapNotNull { (number, at) -> (at as? Long)?.let { number to it } }.toMap()

    private fun save(context: Context, numbers: Map<String, Long>) {
        prefs(context).edit().clear().apply { numbers.forEach { (number, at) -> putLong(number, at) } }.apply()
    }
}

/** The newest [max] numbers dialled within the window. */
internal fun keepDialled(numbers: Map<String, Long>, nowMs: Long, max: Int): Map<String, Long> =
    numbers.entries.filter { it.value >= nowMs - RecentlyDialled.WINDOW_MS }
        .sortedByDescending { it.value }.take(max).associate { it.key to it.value }
