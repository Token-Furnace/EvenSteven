package org.evensteven.phone.screening

/** Tells whether a caller is somebody the user dialled lately, such as a clinic calling back. */
object RecentlyDialled {
    const val WINDOW_MS: Long = 7L * 24 * 60 * 60 * 1000

    /** Shorter numbers are extensions or service codes and must be equal. */
    private const val MIN_SUBSCRIBER_DIGITS = 7

    fun contains(dialled: Collection<String>, caller: String?, region: String? = null): Boolean =
        dialled.any { sameNumber(it, caller, region) }

    /**
     * People dial national forms (`020 7946 0000`, `011 44 20...`, `*67 902...`)
     * while networks deliver `+44 20...`, so one number may end with the other.
     * Two full `+` numbers must be equal.
     *
     * When [region] is known, compare country-aware E.164 digits (trunk rules) so
     * national dialled forms like RU `8 912...` match `+7912...`. Without region the
     * legacy suffix-join is kept and ambiguous numbers stay separate.
     */
    internal fun sameNumber(dialled: String, caller: String?, region: String? = null): Boolean {
        val a = ScreeningRules.normalize(dialled.substringBefore(',').substringBefore(';'))
        val b = ScreeningRules.normalize(caller)
        if (a.isEmpty() || b.isEmpty()) return false
        if (region != null) {
            val origin = dialled.substringBefore(',').substringBefore(';').removePrefix("*67")
            return ScreeningRules.numbersMatch(caller, origin, region)
        }
        val x = ScreeningRules.canonicalNumber(a).trimStart('0')
        val y = ScreeningRules.canonicalNumber(b).trimStart('0')
        if (x == y) return x.isNotEmpty()
        if (a.startsWith("+") && b.startsWith("+")) return false
        return minOf(x.length, y.length) >= MIN_SUBSCRIBER_DIGITS && (x.endsWith(y) || y.endsWith(x))
    }
}
