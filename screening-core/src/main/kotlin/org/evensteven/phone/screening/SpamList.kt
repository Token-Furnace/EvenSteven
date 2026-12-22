package org.evensteven.phone.screening

/** Why a downloaded file was not accepted as a number list. */
enum class SpamListProblem { WEB_PAGE, NO_NUMBERS, MOSTLY_UNREADABLE, TOO_MANY, INCOMPLETE }

sealed interface SpamListParse {
    data class Ok(val list: SpamList) : SpamListParse
    data class Failed(val problem: SpamListProblem) : SpamListParse
}

/**
 * Phone numbers and number ranges of one list, as full international digits
 * without the `+` (ITU-T E.164: at most 15 digits, so each fits in a Long).
 */
class SpamList private constructor(private val numbers: LongArray, private val ranges: Set<String>) {
    val size: Int get() = numbers.size + ranges.size

    fun contains(internationalDigits: String): Boolean {
        val key = internationalDigits.toLongOrNull() ?: return false
        if (numbers.binarySearch(key) >= 0) return true
        return ranges.isNotEmpty() &&
            (MIN_RANGE_DIGITS..internationalDigits.length).any { internationalDigits.take(it) in ranges }
    }

    /** One entry per line, readable again by [SpamListParser]. */
    fun toText(): String = buildString {
        numbers.forEach { append('+').append(it).append('\n') }
        ranges.forEach { append('+').append(it).append("*\n") }
    }

    companion object {
        const val MIN_RANGE_DIGITS = 5
        internal fun of(entries: Set<String>): SpamList {
            val (ranges, numbers) = entries.partition { it.endsWith("*") }
            return SpamList(
                numbers.map(String::toLong).toLongArray().apply { sort() },
                ranges.map { it.dropLast(1) }.toSet(),
            )
        }
    }
}

object SpamListParser {
    const val MAX_ENTRIES = 200_000

    /** Share of unreadable rows above which the file is probably not a number list. */
    private const val MAX_BAD_SHARE = 0.2

    private val NUMBER_COLUMNS =
        setOf("number", "phone", "phone_number", "phonenumber", "telephone", "tel", "msisdn", "numero", "caller_id")
    private val JSON_FIELD = Regex("\"(\\w+)\"\\s*:\\s*(?:\"([^\"]*)\"|(\\d+))")
    private val JSON_ARRAY_ITEM = Regex("(?<=[\\[,])\\s*(?:\"([^\"]*)\"|(\\d+))\\s*(?=[,\\]])")
    private val PHONE_CHARACTERS = Regex("\\+?[0-9() ./\\-]+\\*?")

    fun parse(text: String, countryCode: String?): SpamListParse {
        val body = text.removePrefix("\uFEFF").trim()
        if (body.startsWith("<")) return SpamListParse.Failed(SpamListProblem.WEB_PAGE)
        val json = body.startsWith("[") || body.startsWith("{")
        // A download cut off half way must not replace a complete list.
        if (json && body.last() != (if (body[0] == '[') ']' else '}')) {
            return SpamListParse.Failed(SpamListProblem.INCOMPLETE)
        }
        val entries = HashSet<String>()
        var bad = 0
        var rows = 0
        for (raw in if (json) jsonValues(body) else lineValues(body)) {
            rows++
            val entry = entry(raw, countryCode)
            if (entry == null) bad++ else entries += entry
            if (entries.size > MAX_ENTRIES) return SpamListParse.Failed(SpamListProblem.TOO_MANY)
        }
        return when {
            entries.isEmpty() -> SpamListParse.Failed(SpamListProblem.NO_NUMBERS)
            bad > rows * MAX_BAD_SHARE -> SpamListParse.Failed(SpamListProblem.MOSTLY_UNREADABLE)
            else -> SpamListParse.Ok(SpamList.of(entries))
        }
    }

    private fun jsonValues(body: String): Sequence<String> {
        val named = JSON_FIELD.findAll(body)
            .filter { it.groupValues[1].lowercase() in NUMBER_COLUMNS }
            .map { it.groupValues[2] + it.groupValues[3] }
        if (named.any()) return named
        return JSON_ARRAY_ITEM.findAll(body).map { it.groupValues[1] + it.groupValues[2] }
    }

    private fun lineValues(body: String): Sequence<String> {
        val lines = body.lineSequence().map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") && !it.startsWith("!") }
        val header = lines.firstOrNull()?.let(::cells).orEmpty()
        val column = header.indexOfFirst { it.lowercase() in NUMBER_COLUMNS }
        return if (column >= 0) lines.drop(1).map { cells(it).getOrElse(column) { "" } }
        else lines.map { cells(it).first() }
    }

    /** Phone columns hold no separators, so quoted commas elsewhere only matter before that column. */
    private fun cells(line: String): List<String> {
        val cells = mutableListOf(StringBuilder())
        var quoted = false
        for (c in line) when {
            c == '"' -> quoted = !quoted
            !quoted && (c == ',' || c == ';' || c == '\t') -> cells += StringBuilder()
            else -> cells.last().append(c)
        }
        return cells.map { it.toString().trim() }
    }

    private fun entry(raw: String, countryCode: String?): String? {
        val value = raw.trim()
        if (!PHONE_CHARACTERS.matches(value)) return null
        if (!value.endsWith("*")) return internationalDigits(value, countryCode)
        val digits = value.filter { it in '0'..'9' }
        // A shorter range would cover a whole country or area code.
        val shortest = if (digits.startsWith("1")) 7 else SpamList.MIN_RANGE_DIGITS
        return if (value.startsWith("+") && digits.length in shortest..15) "$digits*" else null
    }

    /**
     * Full international digits, or null when the country cannot be told.
     * Ten digits alone could be Colombian or American, so numbers without a
     * country code are read only when [countryCode] says where they belong.
     */
    fun internationalDigits(number: String, countryCode: String?): String? {
        val trimmed = number.trim()
        val all = trimmed.filter { it in '0'..'9' }
        val explicit = trimmed.startsWith("+") || all.startsWith("00")
        val digits = if (trimmed.startsWith("+")) all else all.removePrefix("00")
        return when {
            explicit && digits.startsWith("1") -> digits.takeIf(::isPlusOneNumber)
            explicit -> digits.takeIf { it.length in 8..15 && it[0] != '0' }
            // A Chinese 139... number has the shape of a +1 number, so the home country decides.
            (countryCode == null || countryCode == "1") && isPlusOneNumber(digits) -> digits
            countryCode == "1" && isPlusOneNumber("1$digits") -> "1$digits"
            digits.length in 11..15 && digits[0] !in "01" -> digits
            countryCode != null && countryCode != "1" ->
                (countryCode + digits.removePrefix("0")).takeIf { it.length in 10..15 }
            else -> null
        }
    }

    private fun isPlusOneNumber(digits: String) =
        digits.length == 11 && digits[0] == '1' && digits[1] in '2'..'9' && digits[4] in '2'..'9'
}
