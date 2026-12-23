package org.evensteven.phone.screening

/**
 * What the user wants done with a caller that a rule matched. Ordered from
 * mildest to strictest: when several rules match one call, the strictest wins.
 */
enum class CallAction(val key: String) {
    /** The rule does nothing. */
    OFF("off"),

    /** Rings as usual, with a warning on screen. */
    WARN("warn"),

    /** Rings with the tone the user picked for unwanted callers, with a warning. */
    TONE("tone"),

    /** Does not ring; the user still gets the call notification. */
    SILENT_NOTIFY("silent_notify"),

    /** Does not ring and shows nothing; the call is in Recents. */
    SILENT("silent"),

    /** The call is refused. */
    REJECT("reject");

    val isSilent: Boolean get() = this == SILENT_NOTIFY || this == SILENT

    companion object {
        fun of(key: String?): CallAction? = entries.firstOrNull { it.key == key }
    }
}

/** A row of the "set per line" screen. */
data class CallRule(val key: String) {
    companion object {
        val HIDDEN = CallRule("hidden")
        val SCAM_CODE = CallRule("scam_code")
        val COUNTRY = CallRule("country")
        val NOT_CONTACT = CallRule("not_contact")

        /** One list the user added. */
        fun spamList(id: String) = CallRule("list:$id")

        /** A service asked about each caller while the phone rings. */
        fun lookup(provider: String) = CallRule("lookup:$provider")
    }

    val isLookup: Boolean get() = key.startsWith("lookup:")

    val isSpamList: Boolean get() = key.startsWith("list:")

    /** False for a name this version does not know. It may be the damaged name of a lookup. */
    internal val isKnown: Boolean
        get() = isLookup || isSpamList || this in setOf(HIDDEN, SCAM_CODE, COUNTRY, NOT_CONTACT)

    /**
     * What applies until the user chooses. A lookup sends the caller's number
     * away, so it never starts by itself. Most callers nobody saved are
     * harmless, so [NOT_CONTACT] is quiet too.
     */
    val defaultAction: CallAction
        get() = if (isLookup || this == NOT_CONTACT) CallAction.OFF else CallAction.WARN
}

/**
 * The user's choices. A line is named by its ring-settings key (`sim:3`,
 * `sip:<account id>`), so both features mean the same line.
 *
 * Order: the line's own choice, then the choice for [ALL_LINES], then
 * [CallRule.defaultAction].
 */
data class ScreeningActions(
    val choices: Map<String, Map<CallRule, CallAction>> = emptyMap(),
) {
    fun actionFor(line: String?, rule: CallRule): CallAction {
        val chosen = choices[line]?.get(rule) ?: choices[ALL_LINES]?.get(rule) ?: rule.defaultAction
        // ScamCallCheck's terms: "Data may be incomplete or wrong; do not rely on it
        // as the sole basis for any decision." So a lookup can only warn. Any other
        // stored value is not the user's consent to send the number, so it is off.
        return if (rule.isLookup && chosen != CallAction.WARN) CallAction.OFF else chosen
    }

    /** Whether the caller's number may be sent to [rule]'s service. Never while the line is unknown. */
    fun mayLookUp(line: String?, rule: CallRule): Boolean =
        line != null && line != UNKNOWN_SIM && rule.isLookup && actionFor(line, rule) == CallAction.WARN

    /**
     * The lines a SIM call may be on while its SIM is not known: Android's call
     * screening service is not told. [ScreeningRules.decide] then does only what
     * all of them agree on; the in-call service knows the SIM and applies its own
     * choice. While the SIMs cannot be read, every SIM with a choice counts.
     */
    fun possibleSimLines(knownSims: Collection<String>): Collection<String> =
        knownSims.ifEmpty { choices.keys.filter { it.startsWith("sim") } + ALL_LINES }

    /** [action] null on a line means "same as all lines". */
    fun with(line: String, rule: CallRule, action: CallAction?): ScreeningActions {
        val row = choices[line].orEmpty().let { if (action == null) it - rule else it + (rule to action) }
        return ScreeningActions(if (row.isEmpty()) choices - line else choices + (line to row))
    }

    /** These choices with [byLine] as the only ones for [rule]. */
    fun withRule(rule: CallRule, byLine: Map<String, CallAction>): ScreeningActions {
        val others = choices.keys.fold(this) { kept, line -> kept.with(line, rule, null) }
        return byLine.entries.fold(others) { all, (line, action) -> all.with(line, rule, action) }
    }

    /** What [other] says about its lines, on top of these choices. */
    operator fun plus(other: ScreeningActions) = ScreeningActions(choices + other.choices)

    fun filterLines(keep: (String) -> Boolean) = ScreeningActions(choices.filterKeys(keep))

    /** One choice per line of text: line, rule and action, separated by tabs. */
    fun encode(): String = choices.toSortedMap().flatMap { (line, row) ->
        row.entries.sortedBy { it.key.key }.map { (rule, action) -> "$line\t${rule.key}\t${action.key}" }
    }.joinToString("\n")

    companion object {
        const val ALL_LINES = "all"

        /** The ring-settings key of a SIM call whose SIM could not be told. */
        private const val UNKNOWN_SIM = "sim:unknown"

        private val LINE_NAME = Regex("""all|sip:\S+|sim:(\d+|unknown)|sim-slot:\d+|sim-handle:\S+""")

        /**
         * A row that cannot be read is dropped, so its default applies; it never blocks a call.
         *
         * Lookups fail closed, because they send the caller's number away. When a row that is, or
         * may have been, a lookup cannot be read or contradicts another, every lookup is OFF for
         * its line instead of following [ALL_LINES]. When the line cannot be read either, no
         * lookup is left on.
         */
        fun decode(text: String?): ScreeningActions {
            var read = ScreeningActions()
            val lookups = mutableSetOf<CallRule>()
            val doubtfulLines = mutableSetOf<String>()
            var lookupsReadable = true
            for (row in text.orEmpty().lineSequence().filter { it.isNotBlank() }) {
                val parts = row.split('\t')
                val action = CallAction.of(parts.getOrNull(2)).takeIf { parts.size == 3 }
                val rule = CallRule(parts.getOrNull(1).orEmpty().trim())
                if (rule.isKnown && !rule.isLookup) {
                    // Not trimmed: a damaged row must not start to reject calls.
                    if (action != null) read = read.with(parts[0], CallRule(parts[1]), action)
                    continue
                }
                val line = parts[0].trim()
                if (rule.isLookup) lookups += rule
                val earlier = read.choices[line]?.get(rule)
                when {
                    !LINE_NAME.matches(line) -> lookupsReadable = false
                    !rule.isLookup || action == null || (earlier != null && earlier != action) -> doubtfulLines += line
                    else -> read = read.with(line, rule, action)
                }
            }
            if (!lookupsReadable) return read.withoutLookups()
            for (line in doubtfulLines) for (rule in lookups) read = read.with(line, rule, CallAction.OFF)
            return read
        }
    }

    private fun withoutLookups() = ScreeningActions(
        choices.mapValues { (_, row) -> row.filterKeys { !it.isLookup } }.filterValues { it.isNotEmpty() },
    )

    /**
     * These choices with only the lookups that are safe to carry in a backup. `sim:1` can be
     * another SIM on another phone, so a lookup turned on for a SIM number or slot is left out.
     * The same SIM can have another name there, and would then follow [ALL_LINES]. So a lookup
     * that any SIM has off is not on for all lines either. What [onThisPhone] has off for a SIM
     * stays off, and what it has off for all lines stays off for every line. Both stay stored:
     * the same backup may be restored again.
     */
    fun withPortableLookups(onThisPhone: ScreeningActions = ScreeningActions()): ScreeningActions {
        fun off(from: ScreeningActions) = from.choices.filterKeys { isSim(it) || it == ALL_LINES }
            .mapValues { (_, row) -> row.filter { (rule, action) -> rule.isLookup && isOff(action) }.keys }
        val offHere = off(onThisPhone)
        val offAnywhere = (off(this).values + offHere.values).flatten().toSet()
        val portable = choices.mapValues { (line, row) ->
            row.filter { (rule, action) ->
                when {
                    !rule.isLookup || isOff(action) -> true
                    rule in offHere[ALL_LINES].orEmpty() -> false
                    line == ALL_LINES -> rule !in offAnywhere
                    isSim(line) -> line.startsWith("sim-handle:")
                    else -> true
                }
            }
        }.filterValues { it.isNotEmpty() }
        return offHere.entries.fold(ScreeningActions(portable)) { kept, (line, rules) ->
            rules.fold(kept) { all, rule -> all.with(line, rule, CallAction.OFF) }
        }
    }

    private fun isSim(line: String) = line.startsWith("sim")

    /** Whether [action], chosen for a lookup, does not allow it. */
    private fun isOff(action: CallAction) = action != CallAction.WARN
}
