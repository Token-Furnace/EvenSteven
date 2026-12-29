package org.evensteven.phone.voicemail

/** A phone number said in a message: which words it covers and its digits. */
data class SpokenNumber(val firstWord: Int, val lastWord: Int, val digits: String)

/**
 * Finds phone numbers in a transcript, written ("555-0199", "(902) 555 0199") or spoken ("five five
 * five, oh one nine nine", "double five"). Only runs of 7 to 15 digits count (E.164 allows at most 15), so
 * times, prices and emergency numbers are never offered as a number to call.
 */
internal fun spokenNumbers(words: List<String>): List<SpokenNumber> {
    val found = mutableListOf<SpokenNumber>()
    var first = -1
    var last = -1
    var repeat = 1
    val digits = StringBuilder()
    fun close() {
        if (first >= 0 && digits.count(Char::isDigit) in 7..15) found += SpokenNumber(first, last, digits.toString())
        first = -1
        repeat = 1
        digits.clear()
    }
    words.forEachIndexed { i, raw ->
        val word = raw.trim('.', ',', ';', ':', '!', '?', '"', '\'').lowercase()
        val times = REPEATS[word]
        val piece = DIGIT_WORDS[word] ?: written(word)
        when {
            times != null -> repeat = times
            piece == null || (piece.startsWith("+") && digits.isNotEmpty()) -> {
                close()
                if (piece != null) {
                    first = i; last = i
                    digits.append(piece)
                }
            }
            else -> {
                if (first < 0) first = i
                last = i
                repeat(if (piece.length == 1) repeat else 1) { digits.append(piece) }
                repeat = 1
                // A sentence ends here: the next digits belong to something else.
                if (raw.endsWith('.') || raw.endsWith('?') || raw.endsWith('!')) if (digits.length >= 7) close()
            }
        }
    }
    close()
    return found
}

/** Digits of a word such as `(555)` or `555-0199`; null when it is no part of a phone number. */
private fun written(word: String): String? {
    if (!Regex("""\+?[0-9()\-./]+""").matches(word)) return null
    // 3/4, 1.50 and 2026-12-29 are fractions, prices and dates.
    if ('/' in word || Regex("""\d+\.\d{1,2}""").matches(word) || Regex("""\d{4}-\d\d-\d\d""").matches(word)) return null
    return word.filter { it.isDigit() || it == '+' }.ifEmpty { null }
}

private val DIGIT_WORDS = mapOf(
    "zero" to "0", "oh" to "0", "o" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4",
    "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9",
)
private val REPEATS = mapOf("double" to 2, "triple" to 3)
