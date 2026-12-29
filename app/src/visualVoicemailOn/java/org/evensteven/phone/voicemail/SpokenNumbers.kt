package org.evensteven.phone.voicemail

/** A phone number said in a message: which words it covers and its digits. */
data class SpokenNumber(val firstWord: Int, val lastWord: Int, val digits: String)

/**
 * Finds phone numbers in a transcript, written ("555-0199", "(902) 555 0199") or spoken ("five five
 * five, oh one nine nine", "fifty five", "eight hundred", "double five"). Only complete numbers count
 * ([complete]), so times, prices, emergency numbers and numbers of which the speech engine missed a
 * digit are never offered as a number to call.
 */
internal fun spokenNumbers(words: List<String>): List<SpokenNumber> {
    val found = mutableListOf<SpokenNumber>()
    var first = -1
    var last = -1
    var repeat = 1
    // "fifty" is 50 unless a digit follows: "fifty five" is 55.
    var tens = false
    // Where the zeros of "hundred" begin: "nine hundred two" is written for 902 as well as for 9002.
    var hundred = -1
    val digits = StringBuilder()
    fun close() {
        if (tens) digits.append('0')
        tens = false
        if (first >= 0) {
            // The two readings differ by one digit, so at most one of them is a complete number.
            val readings = listOf(digits.toString()) + if (hundred >= 0) listOf(digits.removeRange(hundred, hundred + 1).toString()) else emptyList()
            readings.firstOrNull(::complete)?.let { found += SpokenNumber(first, last, it) }
        }
        hundred = -1
        first = -1
        repeat = 1
        digits.clear()
    }
    words.forEachIndexed { i, raw ->
        val word = raw.trim('.', ',', ';', ':', '!', '?', '"', '\'').lowercase()
        val times = REPEATS[word]
        val spoken = DIGIT_WORDS[word]
        val piece = spoken ?: TEENS[word] ?: TENS[word] ?: written(word)
        if (tens && piece != null && (spoken == null || spoken == "0")) digits.append('0')
        if (piece != null) tens = false
        when {
            // "eight hundred" in front of a toll-free number.
            word == "hundred" && i == last + 1 && digits.isNotEmpty() -> {
                last = i
                if (hundred < 0) hundred = digits.length
                digits.append("00")
            }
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
                tens = word in TENS
                // A sentence ends here: the next digits belong to something else.
                if (raw.endsWith('.') || raw.endsWith('?') || raw.endsWith('!')) if (digits.length >= 7) close()
            }
        }
    }
    close()
    return found
}

/**
 * A whole number of the North American plan: 7 digits, 10, or 11 with the 1 in front, where neither
 * area code nor exchange begins with 0 or 1; or a foreign one after "+" or 011 (E.164: at most 15 digits).
 */
private fun complete(digits: String): Boolean =
    Regex("""1?([2-9]\d\d)?[2-9]\d{6}""").matches(digits) && digits.length != 8 || Regex("""(\+|011)[1-9]\d{6,14}""").matches(digits)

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
private val TEENS = mapOf(
    "ten" to "10", "eleven" to "11", "twelve" to "12", "thirteen" to "13", "fourteen" to "14", "fifteen" to "15",
    "sixteen" to "16", "seventeen" to "17", "eighteen" to "18", "nineteen" to "19",
)
private val TENS = mapOf(
    "twenty" to "2", "thirty" to "3", "forty" to "4", "fifty" to "5", "sixty" to "6", "seventy" to "7",
    "eighty" to "8", "ninety" to "9",
)
private val REPEATS = mapOf("double" to 2, "triple" to 3)
