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
        return strippedUri.filter { it in '0'..'9' || it == '+' || it == '*' || it == '#' }
    }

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
