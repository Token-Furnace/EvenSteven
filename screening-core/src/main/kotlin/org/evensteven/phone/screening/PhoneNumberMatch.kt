package org.evensteven.phone.screening

/** How a saved contact or list entry relates to an incoming number. */
enum class NumberRelation { SAME, DIFFERENT, UNCLEAR }

/**
 * Complete-number matching shared by saved-contact answers (#1458) and
 * [ScreeningRules.numbersMatch]. No second parser: every reading comes from
 * [CountryPhoneReader].
 *
 * RFC 3966 §§5.1.4–5.1.5: a global number carries its own context (its country
 * code), so two numbers are compared as complete identities, never by suffix.
 * A shared suffix is not evidence of the same number.
 */
object PhoneNumberMatch {

    /**
     * The relation between the incoming [raw] number and a saved/list
     * [candidate]. [regionIso] is the line's home country when known; SIP lines
     * have none (null). [NumberRelation.UNCLEAR] means the candidate cannot be
     * read well enough to prove it is another number.
     */
    fun relation(raw: String?, candidate: String?, regionIso: String?): NumberRelation {
        val a = CountryPhoneReader.phoneText(raw) ?: return NumberRelation.UNCLEAR
        val b = CountryPhoneReader.phoneText(candidate) ?: return NumberRelation.UNCLEAR
        if (a == b) return NumberRelation.SAME

        val first = CountryPhoneReader.internationalDigits(a, regionIso)
        val second = CountryPhoneReader.internationalDigits(b, regionIso)
        // A bare ten/eleven digit number may also be read as a complete North
        // American number. Keep both possible complete readings of each side:
        // only disjoint reading sets prove the numbers different (#1458).
        val firstNanp = bareNanpReading(a, regionIso)
        val secondNanp = bareNanpReading(b, regionIso)
        if (first != null && second != null && first == second) return NumberRelation.SAME
        val readingsA = listOfNotNull(first, firstNanp).toSet()
        val readingsB = listOfNotNull(second, secondNanp).toSet()
        if (readingsA.isNotEmpty() && readingsB.isNotEmpty() &&
            readingsA.none { it in readingsB }
        ) {
            return NumberRelation.DIFFERENT
        }

        val aDigits = a.removePrefix("+")
        val bDigits = b.removePrefix("+")
        // Some networks deliver a global number without its plus (SMS #1473;
        // SIP calls #1458). Outside a known non-NANP country's own numbering
        // plan, equal complete digits are the same identity unless complete
        // readings above already disagreed. A known non-NANP home keeps its
        // country context, e.g. +34... vs bare 34... in ES stays separate.
        val equalDigitsAllowed = regionIso == null || CallerCountry.callingCode(regionIso) == "1"
        if (equalDigitsAllowed && aDigits == bDigits) return NumberRelation.SAME
        // A region-read national form can match the other side's bare digits.
        if (equalDigitsAllowed && first != null && first == bDigits) return NumberRelation.SAME
        if (equalDigitsAllowed && second != null && second == aDigits) return NumberRelation.SAME

        // Legacy North American fold (1 + 10 digits <-> 10 digits), only while
        // no non-NANP home country disagrees.
        if (regionIso == null || CallerCountry.callingCode(regionIso) == "1") {
            if (ScreeningRules.canonicalNumber(a) == ScreeningRules.canonicalNumber(b)) {
                return NumberRelation.SAME
            }
        }

        if (provablyDifferent(a, b, first, second)) return NumberRelation.DIFFERENT
        return NumberRelation.UNCLEAR
    }

    /**
     * Index of the first answer that is the same number. When none is
     * confirmed, the first unclear answer is kept (only a provably different
     * number is dropped); null when every answer is provably another number.
     */
    fun chooseAnswer(caller: String?, regionIso: String?, answers: List<String?>): Int? {
        var firstUnclear: Int? = null
        answers.forEachIndexed { index, saved ->
            when (relation(caller, saved, regionIso)) {
                NumberRelation.SAME -> return index
                NumberRelation.UNCLEAR -> if (firstUnclear == null) firstUnclear = index
                NumberRelation.DIFFERENT -> Unit
            }
        }
        return firstUnclear
    }

    private fun bareNanpReading(number: String, regionIso: String?): String? {
        if (number.startsWith("+")) return null
        if (regionIso != null && CallerCountry.callingCode(regionIso) == "1") return null
        // Ten bare digits become the +1 eleven-digit form; eleven digits are
        // read as they stand. Both go through the shared reader.
        return when (number.length) {
            10 -> CountryPhoneReader.internationalDigits("1$number", null)
            11 -> CountryPhoneReader.internationalDigits(number, null)
            else -> null
        }
    }

    /**
     * A side with an explicit `+` carries its country code. A bare number that
     * is at least as long and does not carry a national trunk zero cannot be a
     * national form of that same identity (at least one country-code digit
     * would have to be added).
     */
    private fun provablyDifferent(a: String, b: String, first: String?, second: String?): Boolean {
        val global = when {
            a.startsWith("+") && first != null -> a.removePrefix("+")
            b.startsWith("+") && second != null -> b.removePrefix("+")
            else -> return false
        }
        val bare = if (a.startsWith("+")) b else a
        if (bare.startsWith("+") || bare.startsWith("0")) return false
        if (a.removePrefix("+") == b.removePrefix("+")) return false
        // Russia/Kazakhstan write a national trunk 8 (+7 country code): the
        // same subscriber without a region is ambiguous, not proven different.
        if (bare.startsWith("8") && global.startsWith("7") && bare.length == global.length) {
            return bare.drop(1) != global.drop(1)
        }
        return bare.length >= global.length
    }
}
