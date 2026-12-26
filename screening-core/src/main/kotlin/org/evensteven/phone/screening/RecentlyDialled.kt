package org.evensteven.phone.screening

/** Tells whether a caller is somebody the user dialled lately, such as a clinic calling back. */
object RecentlyDialled {
    const val WINDOW_MS: Long = 7L * 24 * 60 * 60 * 1000

    /** Shorter numbers are extensions or service codes and must be equal. */
    private const val MIN_SUBSCRIBER_DIGITS = 7

    fun contains(dialled: Collection<String>, caller: String?): Boolean =
        dialled.any { sameNumber(it, caller) }

    /**
     * People dial national forms (`020 7946 0000`, `011 44 20...`, `*67 902...`)
     * while networks deliver `+44 20...`, so one number may end with the other.
     * Two full `+` numbers must be equal.
     */
    internal fun sameNumber(dialled: String, caller: String?): Boolean {
        val a = ScreeningRules.normalize(dialled.substringBefore(',').substringBefore(';'))
        val b = ScreeningRules.normalize(caller)
        if (a.isEmpty() || b.isEmpty()) return false
        val x = ScreeningRules.canonicalNumber(a).trimStart('0')
        val y = ScreeningRules.canonicalNumber(b).trimStart('0')
        if (x == y) return x.isNotEmpty()
        if (a.startsWith("+") && b.startsWith("+")) return false
        return minOf(x.length, y.length) >= MIN_SUBSCRIBER_DIGITS && (x.endsWith(y) || y.endsWith(x))
    }
}
