package org.evensteven.phone.screening

/**
 * Offline phone identity only. Never a dial target or permission to send.
 * RFC 3966 §§5.1.4–5.1.5: a global number carries its own context. Read local
 * numbers in the line's numbering plan, never by comparing their suffixes.
 */
object CountryPhoneReader {
    // National presentation rules for the plans we understand. CountryPlans
    // already holds libphonenumber's generalDesc patterns and calling codes.
    private val trunkZero = setOf(
        "GB", "IE", "DE", "FR", "AU", "JP", "ZA", "NG", "NL", "TR", "PH", "PY",
        "NZ", "BE", "AT", "CH", "SE", "FI", "RO", "UA", "KR", "IL", "AE",
    )
    private val noTrunk = setOf(
        "IT", "MX", "DK", "NO", "SG", "CO", "CL", "ES", "PT", "PL", "CZ", "GR", "HK",
    )

    // Origin-specific international access codes. Match before removing
    // a national trunk. In particular 010 is domestic in KR but an exit in JP.
    // Source: Google libphonenumber PhoneNumberMetadata.xml (Apache-2.0).
    private val exits = mapOf(
        "AU" to Regex("^001[14-689]"),
        "JP" to Regex("^010"),
        "KR" to Regex("^00(?:[125689]|3(?:[46]5|91)|7(?:00|27|3|55|6[126]))"),
        "SG" to Regex("^0[0-3][0-9]"),
        "HK" to Regex("^00(?:30|5[09]|[126-9]?)"),
        "IL" to Regex("^0(?:0|1(?:05|[2-9]))"),
        "BR" to Regex("^00(?:1[245]|2[1-35]|31|4[13]|[56]5|99)"),
        "KZ" to Regex("^810"),
        "RU" to Regex("^810"),
    )

    /** A SIP address, sender name, post-dial sequence or service code isn't a number. */
    fun phoneText(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text == "-1" || text == "-2" || text == "-3") return null // Android presentation sentinels
        val body = text.removePrefix("+")
        if (body.any { it !in '0'..'9' && !it.isWhitespace() && it !in "().-/" }) return null
        val digits = body.filter { it in '0'..'9' }
        if (digits.isEmpty()) return null
        return if (text.startsWith("+")) "+$digits" else digits
    }

    private fun exitLength(number: String, home: String?): Int {
        if (number.startsWith("+")) return 1
        val code = CallerCountry.callingCode(home) ?: return 0
        if (code == "1") return if (number.startsWith("011")) 3 else 0
        val pattern = exits[home]
        if (pattern != null) return pattern.find(number)?.value?.length ?: 0
        return if (number.startsWith("00")) 2 else 0
    }

    fun explicitInternational(raw: String?, homeIso: String?): Boolean =
        phoneText(raw)?.let { exitLength(it, homeIso?.uppercase()) > 0 } == true

    /** E.164 digits, without the plus. No inference from language or roaming network. */
    fun internationalDigits(raw: String?, regionIso: String?): String? {
        val number = phoneText(raw) ?: return null
        val home = regionIso?.uppercase()
        val exit = exitLength(number, home)
        if (exit > 0) return number.drop(exit).takeIf { it.length in 8..15 && it[0] != '0' }
        val cc = CallerCountry.callingCode(home)
        if (cc == "1" || home == null) {
            val full = if (cc == "1" && number.length == 10) "1$number" else number
            return full.takeIf(::isNanp)
        }
        if (cc == null || number.length !in 7..15 || number.startsWith("00")) return null
        val subscriber = when (home) {
            in trunkZero -> if (number.startsWith("0")) number.drop(1) else return null
            in noTrunk -> number // Italy's fixed-line zero is significant.
            "IN" -> if (number.startsWith("0")) number.drop(1)
                else if (number.length == 10 && number.first() in '6'..'9') number else return null
            "BR", "CN" -> number.removePrefix("0")
            "HU" -> number.removePrefix("06")
            "RU" -> if (number.startsWith("8")) number.drop(1) else return null
            "KZ" -> number.removePrefix("8")
            // Without a domestic mobile token (15), do not insert a 9 for Argentina.
            "AR" -> number.removePrefix("0")
            else -> return null
        }
        val full = cc + subscriber
        if (full.length !in 8..15) return null
        // Older Lagos landlines in saved history predate the 020 transition.
        if (home == "NG" && subscriber.length == 8 && subscriber.startsWith("1")) return full
        return full.takeIf { CountryPlans.isValidForCountry(it, home) }
    }

    internal fun isNanp(digits: String): Boolean =
        digits.length == 11 && digits[0] == '1' && digits[1] in '2'..'9' && digits[4] in '2'..'9'

    /** Lists supply a calling code. +7 has two plans, resolved by the complete number. */
    fun isoOfCallingCode(cc: String?): String? = when (cc) {
        null -> null
        "1" -> "US"
        else -> CallerCountry.countryForInternationalDigits(cc)
    }
}
