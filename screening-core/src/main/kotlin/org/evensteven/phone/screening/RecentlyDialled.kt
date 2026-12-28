package org.evensteven.phone.screening

/** Tells whether a caller is somebody the user dialled lately, such as a clinic calling back. */
object RecentlyDialled {
    const val WINDOW_MS: Long = 7L * 24 * 60 * 60 * 1000

    fun contains(dialled: Collection<String>, caller: String?, region: String? = null): Boolean =
        dialled.any { sameNumber(it, caller, region) }

    /** Match the complete address before post-dial tones, never an arbitrary suffix. */
    internal fun sameNumber(dialled: String, caller: String?, region: String? = null): Boolean {
        val origin = dialled.substringBefore(',').substringBefore(';').trim().removePrefix("*67")
        if (ScreeningRules.numbersMatch(caller, origin, region)) return true
        // Preserve local seven-digit NANP callbacks. A foreign international
        // number with the same subscriber digits cannot qualify.
        if (region != null && CallerCountry.callingCode(region) != "1") return false
        val local = CountryPhoneReader.phoneText(origin) ?: return false
        if (local.length != 7 || local.first() !in '2'..'9') return false
        val full = CountryPhoneReader.internationalDigits(caller, region ?: "US") ?: return false
        return CountryPhoneReader.isNanp(full) && full.endsWith(local)
    }
}
