package org.evensteven.phone.routing

/**
 * Pure dial-string normalization extracted verbatim from CallRouter.
 * No Android, model, SIP SDK, or feature dependencies.
 */
object DialStringNormalizer {

    /**
     * Strips invisible Unicode bidi / zero-width marks (common when pasting RTL phone numbers)
     * and converts Arabic-Indic, Persian, and full-width Unicode digits to ASCII 0-9.
     */
    fun stripInvisibleBidi(input: String): String = buildString(input.length) {
        for (ch in input) {
            val isInvisibleBidi = ch in '\u200B'..'\u200F' ||
                ch in '\u202A'..'\u202E' ||
                ch in '\u2066'..'\u2069' ||
                ch == '\uFEFF' ||
                ch == '\u061C'
            if (!isInvisibleBidi) append(ch)
        }
    }

    fun normalizeUnicodeDigits(input: String): String = buildString(input.length) {
        for (ch in stripInvisibleBidi(input)) {
            if (ch.isDigit() && ch !in '0'..'9') {
                val value = Character.getNumericValue(ch)
                if (value in 0..9) append(('0'.code + value).toChar())
            } else {
                append(ch)
            }
        }
    }

    fun extractEmergencyCandidate(input: String): String {
        val asciiDigits = normalizeUnicodeDigits(input).trim()
        val strippedUri = asciiDigits
            .removePrefix("tel:")
            .removePrefix("TEL:")
            .removePrefix("sip:")
            .removePrefix("SIP:")
            .removePrefix("sips:")
            .removePrefix("SIPS:")
            .substringBefore('@')
            .substringBefore(';')
        // The candidate is the leading dial segment only: digits embedded in an
        // alphabetic SIP name ("office911@pbx") are a name, not a dialed number,
        // and a pause/wait character ("911,123", "911p123") ends the segment.
        val head = strippedUri.takeWhile { !it.isLetter() && it != ',' }
        return head.filter { it in '0'..'9' || it == '+' || it == '*' || it == '#' }
    }

    /**
     * True when dialing [input] could reach an emergency number at any point:
     * the whole string, or any part before or after a pause or wait character,
     * also behind a service prefix such as "*67", percent-encoded, or inside
     * `"Name" <sip:...>`. Wider than [extractEmergencyCandidate] on purpose, so
     * use it to protect or refuse a call, never to choose the number to dial.
     */
    fun reachesEmergencyNumber(input: String, isEmergency: (String) -> Boolean): Boolean =
        emergencyCandidates(input).any { it.isNotEmpty() && isEmergency(it) }

    private fun emergencyCandidates(input: String): Sequence<String> = sequence {
        yield(extractEmergencyCandidate(input))
        val text = normalizeUnicodeDigits(input).trim()
        val sources = listOf(text, text.substringAfter('<', "").substringBefore('>'))
        for (source in sources.flatMap { listOf(it, percentDecoded(it)) }.distinct()) {
            val user = source.trim().replace(URI_SCHEME, "").substringBefore('@')
            // "p" and "w" are pauses in a number but plain letters in a SIP name.
            val isName = user.any { it.isLetter() && it !in "pPwW" }
            for (part in user.split(if (isName) PAUSES else PAUSES_AND_LETTERS) + user) {
                // Digits inside an alphabetic name ("office911") are not a dialed
                // emergency number; only digit-only segments can reach one.
                if (part.any { it.isLetter() }) continue
                val digits = part.filter { it in '0'..'9' || it in "+*#" }
                for (number in listOf(digits, digits.replace(SERVICE_PREFIX, ""), digits.trimStart('*', '#'))) {
                    yield(number)
                    val national = number.removePrefix("+")
                    yield(national)
                    yield(national.removePrefix("1"))
                }
            }
        }
    }

    private fun percentDecoded(text: String): String =
        PERCENT_ENCODED.replace(text) { it.groupValues[1].toInt(16).toChar().toString() }

    private val URI_SCHEME = Regex("^(tel|sips?):", RegexOption.IGNORE_CASE)
    private val PAUSES = Regex("[,;]")
    private val PAUSES_AND_LETTERS = Regex("[,;pPwW]")
    private val PERCENT_ENCODED = Regex("%([0-9A-Fa-f]{2})")

    /** "*67", "#31#", "*31#": two digits, or up to four when "#" closes them. */
    private val SERVICE_PREFIX = Regex("^[*#]{1,2}(\\d{1,4}#|\\d{2})")

    fun normalizeCellularNumber(input: String): String {
        val asciiDigits = normalizeUnicodeDigits(input).trim()
        val stripped = asciiDigits.removePrefix("tel:").removePrefix("TEL:")
        return stripped.filter { it in '0'..'9' || it == '+' || it == '*' || it == '#' || it == ',' || it == ';' }
    }

    fun isSipUriFormat(input: String): Boolean {
        val lower = input.trim().lowercase()
        return lower.startsWith("sip:") || lower.startsWith("sips:") || lower.contains('@')
    }
}
