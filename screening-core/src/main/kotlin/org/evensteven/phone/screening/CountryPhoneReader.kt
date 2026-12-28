package org.evensteven.phone.screening

/**
 * ONE shared country-aware phone-number reader (#1458) with explicit region input.
 *
 * Every consumer that must equate a national form with the international form the
 * network presents (block/allow rules, message threads, call history, contact joins,
 * spam matching) reads numbers through this reader, never its own digit folding.
 *
 * Contract:
 *  - explicit international numbers (`+…`, and home exit codes) are respected as
 *    international and never reinterpreted by the region;
 *  - national forms are read with the trusted region (home country ISO) and expanded
 *    to E.164 digits: trunk prefixes dropped or replaced, significant zeros preserved
 *    where the country keeps them (Italy fixed lines keep their leading 0);
 *  - a number that cannot be attributed (no region, ambiguous, unknown country, wrong
 *    shape) stays SEPARATE: null, never guessed, never folded onto another country;
 *  - NANP keeps its device-proven fold: an 11-digit leading-`1` number equates with its
 *    10-digit national form inside North America only.
 */
object CountryPhoneReader {

    /** Country profile: national trunk prefix, keeps leading zero internationally. */
    data class Profile(val trunk: String? = null, val keepZero: Boolean = false)

    val PROFILES: Map<String, Profile> = mapOf(
        "GB" to Profile("0"), "IE" to Profile("0"), "DE" to Profile("0"), "FR" to Profile("0"),
        "AU" to Profile("0"), "IN" to Profile("0"), "JP" to Profile("0"), "ZA" to Profile("0"),
        "NG" to Profile("0"), "RU" to Profile("8"), "NL" to Profile("0"), "IT" to Profile(keepZero = true),
        "TR" to Profile("0"), "PH" to Profile("0"),
        "BR" to Profile(), "CN" to Profile(), "MX" to Profile(), "DK" to Profile(),
        "NO" to Profile(), "SG" to Profile(), "CO" to Profile(),
        "CL" to Profile(), "PY" to Profile("0"), "KZ" to Profile(),
    )

    /** E.164 shape: 8..15 digits, first digit not 0. */
    fun e164ish(digits: String): Boolean = digits.length in 8..15 && digits[0] != '0'

    /** Country code of [homeIso] as dialled from home, or null. */
    fun callingCode(homeIso: String?): String? = CallerCountry.callingCode(homeIso)

    /** True when [raw] carries its own country code (`+` or the home exit code). */
    fun explicitInternational(raw: String?, homeIso: String?): Boolean {
        val t = raw?.trim().orEmpty()
        if (t.startsWith("+")) return true
        val home = homeIso?.uppercase()
        val cc = home?.let(CallerCountry::callingCode)
        return when {
            cc == "1" && t.startsWith("011") -> true
            cc != null && cc != "1" && t.startsWith("00") -> true
            else -> false
        }
    }

    /**
     * E.164 digits without `+`, or null when the number cannot be read.
     * [regionIso] is the trusted home country ISO (the line's country); null means
     * no region, so only numbers that carry their own country code are read.
     */
    fun internationalDigits(raw: String?, regionIso: String?): String? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return null
        val digits = t.filter { it in '0'..'9' }
        if (digits.isEmpty()) return null
        val home = regionIso?.uppercase()?.takeIf { it.length == 2 && it.all { c -> c.isLetter() } }
        val cc = home?.let(CallerCountry::callingCode)
        return when {
            t.startsWith("+") -> digits.takeIf(::e164ish)
            explicitInternational(t, home) -> exitCodeDigits(t, home)?.takeIf(::e164ish)
            (home == null || cc == "1") && digits.length == 11 && digits[0] == '1' && nanpShape(digits.drop(1)) -> digits
            cc == "1" -> nanpReading(digits, home)
            home != null -> national(home, digits)
            else -> null
        }
    }

    /** `011…`/`00…` international dialling from home folds onto the `+` form. */
    fun exitCodeDigits(raw: String, homeIso: String?): String? {
        val t = raw.trim()
        val digits = t.filter { it in '0'..'9' }
        val home = homeIso?.uppercase()
        val cc = home?.let(CallerCountry::callingCode)
        val rest = when {
            t.startsWith("+") -> digits
            cc == "1" -> digits.removePrefix("011").takeIf { it.length != digits.length } ?: return null
            cc != null -> digits.removePrefix("00").takeIf { it.length != digits.length } ?: return null
            else -> return null
        }
        return rest.takeIf(::e164ish)
    }

    private fun nanpShape(ten: String): Boolean =
        ten.length == 10 && ten[0] in '2'..'9' && ten[3] in '2'..'9'

    /** NANP home: 10 digits, or 11 digits already carrying `1`. Shape-valid NANP reads (area assignment not required for list reading). */
    private fun nanpReading(digits: String, home: String?): String? {
        val ten = when {
            digits.length == 11 && digits[0] == '1' -> digits.drop(1)
            digits.length == 10 -> digits
            else -> return null
        }
        if (!nanpShape(ten)) return null
        return "1$ten"
    }

    /** Area code assigned to some North American plan member (US/CA split not needed to read). */
    fun nanpAreaAssigned(area: String): Boolean =
        CountryGroup.entries.any { g -> g.prefixesByCountry.values.any { prefixes -> prefixes.any { it == "1$area" } } }

    /** ISO country whose first prefix is [cc], for callers that know the calling code only. */
    fun isoOfCallingCode(cc: String?): String? {
        if (cc == null) return null
        if (cc == "1") return "US"
        return CountryGroup.entries.flatMap { it.prefixesByCountry.entries }
            .firstNotNullOfOrNull { (iso, prefixes) -> prefixes.firstOrNull { it == cc }?.let { iso } }
    }

    /** National form of [home] expanded to E.164: trunk rules, significant zeros kept per profile. */
    private fun national(home: String, digits: String): String? {
        val profile = PROFILES[home] ?: return null
        val cc = CallerCountry.callingCode(home) ?: return null
        var rest = digits
        val trunk = profile.trunk
        if (trunk != null) {
            // A national number for a trunk-using country must carry the trunk.
            if (!(rest.startsWith(trunk) && rest.length > trunk.length)) return null
            rest = rest.drop(trunk.length)
        }
        val subscriber = if (profile.keepZero && rest.startsWith("0")) rest else rest.removePrefix("0")
        if (subscriber.isEmpty()) return null
        val full = cc + subscriber
        return full.takeIf(::e164ish)
    }
}
