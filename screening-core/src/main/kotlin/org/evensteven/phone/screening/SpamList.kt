package org.evensteven.phone.screening

/** Why a downloaded file was not accepted as a number list. */
enum class SpamListProblem { WEB_PAGE, NO_NUMBERS, MOSTLY_UNREADABLE, TOO_MANY, INCOMPLETE, UNSUPPORTED_COUNTRY }

sealed interface SpamListParse {
    data class Ok(val list: SpamList) : SpamListParse
    data class Failed(val problem: SpamListProblem) : SpamListParse
}

/**
 * Outcome of strict validation (#958): the accepted snapshot plus the three
 * counts the install-choice UI must show verbatim. Wholesale failures reuse
 * [SpamListParse.Failed] problems (web page, incomplete, too many, and
 * mostly-unreadable — the last keeps the safeguard that a garbage file is
 * refused outright instead of offering its valid-looking tail).
 */
sealed interface SpamListValidation {
    data class Accepted(
        val valid: SpamList,
        val validCount: Int,
        val rejectedCount: Int,
        val duplicateCount: Int,
    ) : SpamListValidation

    data class Failed(val problem: SpamListProblem) : SpamListValidation
}

/**
 * Phone numbers and number ranges of one list, as full international digits
 * without the `+` (ITU-T E.164: at most 15 digits, so each fits in a Long).
 */
class SpamList private constructor(private val numbers: LongArray, private val ranges: Set<String>) {
    val size: Int get() = numbers.size + ranges.size

    /**
     * About how many numbers this list matches: one per number row, and for a
     * range every full number behind it (`+1` and 6 more digits cover 10,000).
     */
    val coveredCount: Long
        get() = numbers.size + ranges.sumOf { range ->
            var span = 1L
            repeat(fullLength(range) - range.length) { span *= 10 }
            span
        }

    fun contains(internationalDigits: String): Boolean {
        val key = internationalDigits.toLongOrNull() ?: return false
        if (numbers.binarySearch(key) >= 0) return true
        return ranges.isNotEmpty() &&
            (MIN_RANGE_DIGITS..internationalDigits.length).any { internationalDigits.take(it) in ranges }
    }

    /** Exact entries stored in this list: full numbers, or range prefixes with `*`. */
    fun entries(): Set<String> = HashSet<String>(size).apply {
        numbers.forEach { add(it.toString()) }
        ranges.forEach { add("$it*") }
    }

    /** This list without exact entries that another installed list already owns. */
    fun excluding(owned: Set<String>): SpamList {
        if (owned.isEmpty()) return this
        val entries = entries()
        return of(entries.filterTo(HashSet()) { it !in owned })
    }

    /** One entry per line, readable again by [SpamListParser]. */
    fun toText(): String = buildString {
        numbers.forEach { append('+').append(it).append('\n') }
        ranges.forEach { append('+').append(it).append("*\n") }
    }

    companion object {
        const val MIN_RANGE_DIGITS = 5

        /** An installed list whose entries are all duplicates of other lists: readable, matches nothing. */
        fun empty(): SpamList = SpamList(LongArray(0), emptySet())

        /**
         * Digits of a full number with its country code: 11 for +1 and Chile (56),
         * 12 for Colombia (57), Paraguay (595) and most other countries.
         */
        private fun fullLength(range: String) = if (range.startsWith("1") || range.startsWith("56")) 11 else 12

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

    /** A longer line is not a row of a number list, and reading its cells could use up the memory. */
    private const val MAX_LINE_LENGTH = 10_000
    private const val MAX_COLUMNS = 64
    private const val WEB_PAGE_SEARCH_LENGTH = 1_000
    private val WEB_PAGE_START = Regex("<(?:!doctype\\s+html|html)\\b", RegexOption.IGNORE_CASE)

    private val NUMBER_COLUMNS =
        setOf("number", "phone", "phone_number", "phonenumber", "telephone", "tel", "msisdn", "numero", "caller_id")
    private val JSON_FIELD = Regex("\"(\\w+)\"\\s*:\\s*(?:\"([^\"]*)\"|(\\d+))")
    private val JSON_ARRAY_ITEM = Regex("(?<=[\\[,])\\s*(?:\"([^\"]*)\"|(\\d+))\\s*(?=[,\\]])")
    private val PHONE_CHARACTERS = Regex("\\+?[0-9() ./\\-]+\\*?")

    fun parse(text: String, countryCode: String?): SpamListParse {
        val body = text.removePrefix("\uFEFF").trim()
        if (isWebPage(body)) return SpamListParse.Failed(SpamListProblem.WEB_PAGE)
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

    /**
     * Strict parse for install/refresh validation (#958): every row must be
     * valid FOR ITS RESOLVED COUNTRY (see CallerCountry.isValidForCountry)
     * and, when [declaredScopeIso] is non-empty, inside that scope. With an
     * empty scope (a typed custom address) only verifiable international
     * rows pass — bare national rows are rejected, never guessed from the
     * device. Garbage is rejected, never coerced into digits; ambiguous
     * rows (unassigned area code, unknown prefix) are dropped. Duplicates
     * of accepted entries collapse and are counted separately, including
     * entries already present in [alreadyInstalled] (cross-list dedupe): those
     * are dropped from the snapshot, not refused.
     */
    fun parseValidated(
        text: String,
        declaredScopeIso: Set<String>,
        homeCountryCode: String?,
        alreadyInstalled: Set<String> = emptySet(),
    ): SpamListValidation {
        val body = text.removePrefix("\uFEFF").trim()
        if (isWebPage(body)) return SpamListValidation.Failed(SpamListProblem.WEB_PAGE)
        val json = body.startsWith("[") || body.startsWith("{")
        if (json && body.last() != (if (body[0] == '[') ']' else '}')) {
            return SpamListValidation.Failed(SpamListProblem.INCOMPLETE)
        }
        val entries = HashSet<String>()
        var rejected = 0
        var duplicates = 0
        var rows = 0
        var unsupported = 0
        for (raw in if (json) jsonValues(body) else lineValues(body)) {
            rows++
            val entry = validatedEntry(raw, declaredScopeIso, homeCountryCode)
            if (entry == null && isFromUnsupportedCountry(raw)) unsupported++
            when {
                entry == null -> rejected++
                !entries.add(entry) -> duplicates++
                entry in alreadyInstalled -> duplicates++
            }
            if (entries.size > MAX_ENTRIES) return SpamListValidation.Failed(SpamListProblem.TOO_MANY)
        }
        return when {
            // Zero valid rows: refuse outright (explanation via the error).
            // With at least one valid row the caller gets the counts and the
            // user's explicit install-valid-only choice decides — the legacy
            // mostly-unreadable share guard lives only in [parse].
            entries.isEmpty() -> SpamListValidation.Failed(
                when {
                    rows > 0 && unsupported == rows -> SpamListProblem.UNSUPPORTED_COUNTRY
                    rejected > rows * MAX_BAD_SHARE -> SpamListProblem.MOSTLY_UNREADABLE
                    else -> SpamListProblem.NO_NUMBERS
                }
            )
            else -> {
                // A row already owned by another installed list is valid, just
                // not stored again; all-duplicate input installs an empty copy.
                val fresh = if (alreadyInstalled.isEmpty()) entries else entries.filterTo(HashSet()) { it !in alreadyInstalled }
                SpamListValidation.Accepted(SpamList.of(fresh), fresh.size, rejected, duplicates)
            }
        }
    }

    /** A number or range written with its country code, of a country no rows can be validated for. */
    private fun isFromUnsupportedCountry(raw: String): Boolean {
        val value = raw.trim()
        if (!PHONE_CHARACTERS.matches(value)) return false
        val all = value.filter { it in '0'..'9' }
        if (!value.startsWith("+") && !all.startsWith("00")) return false
        val digits = if (value.startsWith("+")) all else all.removePrefix("00")
        val iso = CallerCountry.countryForInternationalDigits(digits) ?: return false
        return iso !in CallerCountry.VALIDATED_COUNTRIES
    }

    private fun validatedEntry(raw: String, declaredScopeIso: Set<String>, homeCountryCode: String?): String? {
        val value = raw.trim()
        if (!PHONE_CHARACTERS.matches(value)) return null
        if (value.endsWith("*")) {
            val digits = value.filter { it in '0'..'9' }
            val shortest = if (digits.startsWith("1")) 7 else SpamList.MIN_RANGE_DIGITS
            if (!value.startsWith("+") || digits.length !in shortest..15) return null
            // Toll-free wildcards are never admitted (boss958 full-number-only
            // decision): they fall through to iso resolution, which rejects
            // them because toll-free NPAs belong to no country in the tables.
            val iso = CallerCountry.countryForPrefix(digits) ?: return null
            if (declaredScopeIso.isNotEmpty() && iso !in declaredScopeIso) return null
            // Provably valid range (#958 review): prefix alone never enough.
            if (!CallerCountry.isValidRangePrefix(digits, iso)) return null
            return "$digits*"
        }
        val digits = validatedDigits(value, declaredScopeIso, homeCountryCode) ?: return null
        // Shared toll-free (#958 decision): valid full numbers only, and only
        // where the list explicitly declares shared US+Canada coverage.
        // Never attributed to a country, never counted as Canadian.
        if (CallerCountry.isSharedTollFree(digits)) {
            return digits.takeIf { declaredScopeIso.containsAll(setOf("US", "CA")) }
        }
        val iso = CallerCountry.countryForInternationalDigits(digits) ?: return null
        if (declaredScopeIso.isNotEmpty() && iso !in declaredScopeIso) return null
        return digits.takeIf { CallerCountry.isValidForCountry(it, iso) }
    }

    private fun validatedDigits(value: String, declaredScopeIso: Set<String>, homeCountryCode: String?): String? {
        val explicit = value.startsWith("+") || value.filter { it in '0'..'9' }.startsWith("00")
        if (!explicit && declaredScopeIso.isEmpty()) return null
        return internationalDigits(value, homeCountryCode)
    }

    /** A server may print a notice before the page, so the first tag is not always at the start. */
    private fun isWebPage(body: String) =
        body.startsWith("<") || WEB_PAGE_START.containsMatchIn(body.take(WEB_PAGE_SEARCH_LENGTH))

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

    /**
     * The first [MAX_COLUMNS] cells; an overlong line is one empty, unreadable cell.
     * Phone columns hold no separators, so quoted commas elsewhere only matter before that column.
     */
    private fun cells(line: String): List<String> {
        if (line.length > MAX_LINE_LENGTH) return listOf("")
        val cells = mutableListOf(StringBuilder())
        var quoted = false
        for (c in line) when {
            c == '"' -> quoted = !quoted
            !quoted && (c == ',' || c == ';' || c == '\t') -> {
                if (cells.size == MAX_COLUMNS) break
                cells += StringBuilder()
            }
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
     *
     * #1458: national forms are read country-aware through the ONE shared
     * reader [CountryPhoneReader] (trunk prefixes, significant zeros); explicit
     * international numbers keep their old gates byte-for-byte.
     */
    fun internationalDigits(number: String, countryCode: String?): String? {
        val trimmed = number.trim()
        val all = trimmed.filter { it in '0'..'9' }
        val explicit = trimmed.startsWith("+") || all.startsWith("00")
        val digits = if (trimmed.startsWith("+")) all else all.removePrefix("00")
        if (explicit) {
            return when {
                digits.startsWith("1") -> digits.takeIf(::isPlusOneNumber)
                else -> digits.takeIf { it.length in 8..15 && it[0] != '0' }
            }
        }
        // A Chinese 139... number has the shape of a +1 number, so the home country decides.
        if ((countryCode == null || countryCode == "1") && isPlusOneNumber(digits)) return digits
        if (countryCode == "1" && isPlusOneNumber("1$digits")) return "1$digits"
        val iso = CountryPhoneReader.isoOfCallingCode(countryCode)
        var read = CountryPhoneReader.internationalDigits(number, iso)
        if (read == null && countryCode == "7") read = CountryPhoneReader.internationalDigits(number, "KZ")
        if (read != null) return read
        // Legacy fallbacks the reader deliberately refuses (ambiguous shapes) stay refused: null.
        return null
    }

    private fun isPlusOneNumber(digits: String) =
        digits.length == 11 && digits[0] == '1' && digits[1] in '2'..'9' && digits[4] in '2'..'9'
}
