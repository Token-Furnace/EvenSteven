package org.evensteven.phone.screening

/**
 * Separate country reading for the screening rules that act on where a caller
 * comes from: the COUNTRY rule, the one-ring scam codes and the spam lists
 * (#957 cause 2).
 *
 * SIP lines carry no trusted numbering region (#1603 passes homeCountry =
 * null), so the phone's own country cannot read a caller that arrives without
 * `+`. Before this reader such a caller's country was simply unknown and every
 * rule that needs it silently did nothing: a ten-digit North American caller
 * rang even when its country may not ring (S25 evidence on issue #957).
 *
 * Reading stays separate from the per-number rules: deny, allow and the
 * recently-dialled callback keep the caller's homeCountry context exactly as
 * #1603 left them. Here a caller is read by its own number first - the `+`
 * form, then the region - and only a ten-digit North American caller whose
 * area code is assigned to a plan country is read without any region at all.
 * Toll-free and unassigned area codes belong to no country, short PBX
 * extensions and names carry no country, and every one of them keeps ringing:
 * a country that cannot be told is never a reason to act.
 */
object ScreeningCountry {

    /**
     * True when the phone itself is North American, or its country cannot be
     * told: only then is a regionless ten-digit caller read by area code.
     * Other countries dial ten digits too (an Indian mobile, a Colombian
     * line), and a phone outside North America keeps today's ring instead of
     * having its callers guessed North American (issue #957 comment
     * 8171566922).
     */
    fun phoneAllowsNanpGuess(phoneCountry: String?): Boolean =
        phoneCountry == null || CallerCountry.callingCode(phoneCountry.uppercase()) == "1"

    /** E.164 digits without `+`, or null when the caller's country cannot be read. */
    fun internationalDigits(number: String?, region: String?, phoneCountry: String? = null): String? {
        CallerCountry.internationalDigits(number, region)?.let { return it }
        // Unattributable through the region: a ten-digit North American caller
        // is told apart by its area code alone, no home country needed - but
        // only for a phone that is North American or unknown.
        if (region != null) return null
        if (!phoneAllowsNanpGuess(phoneCountry)) return null
        return nanpTenDigits(number)
    }

    /**
     * `1` + the ten digits of a North American caller, or null. The area code
     * must be assigned to a plan country; toll-free and unassigned codes stay
     * unattributable, and a caller that is not ten digits (a PBX extension, a
     * name) never matches.
     *
     * Only a strict phone text is a caller: letters, names and Android's
     * presentation sentinels are not numbers, so a sender such as
     * PROMO9025550117 never folds onto ten digits and cannot false-match a
     * numeric list. An explicit `+` keeps its own international reading; a
     * shape it cannot read stays unattributable instead of being guessed.
     */
    fun nanpTenDigits(number: String?, phoneCountry: String? = null): String? {
        if (!phoneAllowsNanpGuess(phoneCountry)) return null
        val text = number?.trim().orEmpty()
        if (text.startsWith("+")) return null
        if (CountryPhoneReader.phoneText(number) == null) return null
        val digits = ScreeningRules.normalize(number).removePrefix("+")
        if (digits.length != 10) return null
        val full = "1$digits"
        if (!CountryPhoneReader.isNanp(full)) return null
        // The area code must resolve to a country, never a guess: the plan
        // holds "1"+area per country, so an unassigned or toll-free area code
        // leaves the number unattributable exactly as the picker promises.
        return full.takeIf { CallerCountry.countryForInternationalDigits(full) != null }
    }

    /** ISO country of the caller, or null when it cannot be told for certain. */
    fun of(number: String?, region: String?, phoneCountry: String? = null): String? =
        internationalDigits(number, region, phoneCountry)?.let(CallerCountry::countryForInternationalDigits)

    /** The one-ring scam area code the caller comes from, or null. */
    fun scamCode(number: String?, region: String?, phoneCountry: String? = null): String? =
        internationalDigits(number, region, phoneCountry)
            ?.takeIf { it.startsWith("1") }
            ?.substring(1, 4)
            ?.takeIf { it in OneRingScamCodes.all }
}
