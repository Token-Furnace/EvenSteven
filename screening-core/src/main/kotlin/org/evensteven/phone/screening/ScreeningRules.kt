package org.evensteven.phone.screening

/**
 * Configurable, pure Kotlin call-screening rules (Issue #36, corrected policy).
 *
 * No Android dependencies; nothing is activated and no permission is requested.
 *
 * Documented precedence (highest first):
 *  1. screening role not held (start or mid-lookup) -> abandon (fail open:
 *     never respond, so Telecom lets the call proceed)
 *  2. feature disabled -> only the explicit deny list (6) still applies;
 *     every other call rings. Blocking one number is a complete request.
 *  3. withheld presentation -> the user's action for hidden numbers
 *  4. unknown presentation -> allow (fail open)
 *  5. null number or a lone "+" -> allow (fail open: unattributable)
 *  6. explicit deny (normalized digits, NANP-canonicalized: a leading
 *     country-code `1` on an 11-digit number is dropped so `519…` equates
 *     with `+1519…`) -> reject; deny wins over an
 *     explicit-allow entry for the same number and over a saved-contact
 *     identity. Deny is reversible: it is a pure per-evaluation outcome,
 *     never cached, so removing the entry on a later evaluation allows.
 *  7. explicit allow (normalized digits, NANP-canonicalized as above) ->
 *     allow (ring), even for an unsaved or foreign-prefix caller
 *     A number the user dialled in the last days is allowed the same way:
 *     whoever calls back is expected.
 *  8. saved contact -> allow
 *  9. contact lookup missing/error -> allow (fail open)
 * 10. foreign prefix (older versions' setting) -> reject
 * 11. on a spam list the user set to block -> reject
 * 12. every rule that matches is collected (not a contact, scam code,
 *     country) and the strictest of the user's actions for the call's line
 *     applies, see [ScreeningActions]
 * 13. no rule matches, or all are off -> allow (ring)
 * 13. evaluation deadline reached (elapsed >= budget) -> allow (fail open)
 */
data class ScreeningConfig(
    val enabled: Boolean = false,
    /** What to do per rule and line. */
    val actions: ScreeningActions = ScreeningActions(),
    val foreignPrefixes: Set<String> = emptySet(),
    val explicitDeny: Set<String> = emptySet(),
    val explicitAllow: Set<String> = emptySet(),
    /** ISO codes of the only countries that may ring; empty means everywhere. */
    val allowedCountries: Set<String> = emptySet(),
    /** Entries of [OneRingScamCodes] the user unticked. */
    val scamCodeExceptions: Set<String> = emptySet(),
)

enum class CallerPresentation { ALLOWED, WITHHELD, UNKNOWN, UNAVAILABLE }

/** Stable label key (#20 slice 2): null when the caller carries no presentation label (ALLOWED); app-side resolver maps [labelKey] to the localized string resource. */
val CallerPresentation.labelKey: String?
    get() = if (this == CallerPresentation.ALLOWED) null else name

sealed interface CallerIdentity {
    data class Saved(val name: String) : CallerIdentity
    data object Unsaved : CallerIdentity
    data object ContactsUnavailable : CallerIdentity
    data object LookupError : CallerIdentity
}

data class IncomingCall(
    val number: String?,
    val presentation: CallerPresentation = CallerPresentation.ALLOWED,
    val identity: CallerIdentity = CallerIdentity.Unsaved,
    /** ISO country of this phone, needed to read numbers without a `+`. */
    val homeCountry: String? = null,
    /** True while [EmergencyCallbackWindow] is open. */
    val afterEmergencyCall: Boolean = false,
    /** [CallRule.spamList] of every list the user added that names this number. */
    val spamLists: List<CallRule> = emptyList(),
    /** The user dialled this number within [RecentlyDialled.WINDOW_MS]. */
    val recentlyDialled: Boolean = false,
)

/**
 * SMS sender and presentation for SMS-specific screening.
 * Mirrors [IncomingCall] but named for clarity in the SMS context.
 *
 * [identity] defaults to Unsaved exactly like [IncomingCall]; the runtime
 * resolves it from the intake contact lookup (Saved when the sender is a
 * saved contact, ContactsUnavailable/LookupError when attribution is
 * impossible) and the rules fail open on those exactly as calls do.
 * [body] is the assembled message text the keyword rules match.
 */
data class IncomingSms(
    val sender: String?,
    val presentation: CallerPresentation = CallerPresentation.ALLOWED,
    val identity: CallerIdentity = CallerIdentity.Unsaved,
    val body: String = "",
    /** True while [EmergencyCallbackWindow] is open, mirroring [IncomingCall.afterEmergencyCall]. */
    val afterEmergencyCall: Boolean = false,
    /** The user dialled this sender within [RecentlyDialled.WINDOW_MS], mirroring [IncomingCall.recentlyDialled]. */
    val recentlyDialled: Boolean = false,
    /** ISO country of this phone, needed to read senders without a `+` (#1473 repair). */
    val homeCountry: String? = null,
)

/** SMS screening configuration (Issue #448). */
data class SmsScreeningConfig(
    val enabled: Boolean = false,
    val rejectUnknown: Boolean = false,
    val rejectWithheld: Boolean = false,
    val foreignPrefixes: Set<String> = emptySet(),
    val explicitDeny: Set<String> = emptySet(),
    val explicitAllow: Set<String> = emptySet(),
    val keywordRules: Set<String> = emptySet(),  // comma-joined "pattern|action"
)

/**
 * Union the call-screening (#36) explicit deny/allow lists into this SMS
 * config (issue #448: one blocked-sender list where it makes sense).
 * Only the explicit lists are shared — enabled/toggles/foreign prefixes/
 * keyword rules stay SMS-specific. Sharing cannot weaken either side:
 * deny still wins over allow in both matchers, so a number denied for
 * calls is denied for SMS even if SMS-allowed, and vice versa.
 */
fun SmsScreeningConfig.withSharedCallScreeningLists(
    call: ScreeningConfig,
): SmsScreeningConfig = copy(
    explicitDeny = explicitDeny + call.explicitDeny,
    explicitAllow = explicitAllow + call.explicitAllow,
)

/** Document matching for SMS keyword rules. */
sealed interface KeywordMatch {
    data class Match(val action: KeywordAction) : KeywordMatch
    data object NoMatch : KeywordMatch
}

enum class KeywordAction { SILENT_REJECT, REJECT_TO_FOLDER }

enum class RejectReason { EXPLICIT_DENY, UNKNOWN, WITHHELD, FOREIGN, SCAM_CODE, SPAM_LIST }

sealed interface ScreeningDecision {
    data object AllowRing : ScreeningDecision

    /** A call the user's rules matched, with an action milder than refusing it. */
    data class Apply(val action: CallAction, val reason: RejectReason) : ScreeningDecision
    data class SilentReject(val reason: RejectReason) : ScreeningDecision
    data class Reject(val reason: RejectReason) : ScreeningDecision
    data object Abandon : ScreeningDecision
    /** Texts Warn list action applied: deliver normally AND warn (notice app-side, exactly once). */
    data class AllowWarn(val listName: String? = null) : ScreeningDecision
}

/** Which of the user's rules a call matches, before their actions are applied. */
sealed interface CallMatch {
    /** Nothing matches, or the caller must always ring. */
    data object None : CallMatch

    /** On the user's own block list: refused on every line. */
    data class Blocked(val reason: RejectReason) : CallMatch

    data class Rules(val rules: List<CallRule>) : CallMatch
}

object ScreeningRules {

    /** Digits plus a leading '+' when present; used for deny/foreign matching. */
    fun normalize(number: String?): String {
        val raw = number?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val digits = raw.filter { it in '0'..'9' }
        if (digits.isEmpty()) return ""
        return if (raw.startsWith("+")) "+$digits" else digits
    }

    /**
     * Canonical form for per-number allow/deny equality only (device-proven
     * on S25, #36: trunk presents `15199144202` while the user blocks the
     * 10-digit `5199144202`, and the match must still fire). NANP country
     * code `1` is dropped from 11-digit numbers so national and
     * international forms equate. Foreign-prefix matching deliberately
     * does NOT use this (it compares raw digits). Any other length or
     * leading digit is unchanged; note any 11-digit leading-`1` number
     * folds the same way (NANP is the only country bloc with that shape).
     *
     * When [regionIso] is known, the shared [CountryPhoneReader] is used so
     * national and +CC forms equate per country (both directions). Without a
     * region the legacy NANP fold is preserved and ambiguous national numbers
     * stay separate (never cross-country folded).
     */
    fun canonicalNumber(normalized: String, regionIso: String? = null): String {
        val digits = normalized.removePrefix("+")
        val read = CountryPhoneReader.internationalDigits(normalized, regionIso)
        if (read != null) {
            // Keep NANP in the legacy 10-digit key so 10<->11 fold works even
            // when only one side was reader-attributable (no-region case).
            if (read.length == 11 && read.startsWith("1")) return read.substring(1)
            return read
        }
        // Legacy NANP fold: 11-digit leading 1 -> 10-digit national.
        if (digits.length == 11 && digits.startsWith("1")) return digits.substring(1)
        return digits
    }

    /**
     * True when [raw] and [candidate] name the same number for deny/allow
     * equality. Uses the shared [CountryPhoneReader] (country-aware, both
     * directions) when either side can be attributed; falls back to legacy
     * canonical equality so NANP 10<->11 fold works without region and
     * unattributable numbers stay separate.
     */
    private fun numbersMatch(raw: String, candidate: String, regionIso: String?): Boolean {
        val n = normalize(raw)
        val c = normalize(candidate)
        if (n.isEmpty() || c.isEmpty()) return false
        val rn = CountryPhoneReader.internationalDigits(n, regionIso)
        val rc = CountryPhoneReader.internationalDigits(c, regionIso)
        if (rn != null && rc != null) return rn == rc
        // One or both unattributable: legacy canonical equality (NANP fold,
        // same-string match); never cross-country fold. An explicit + form
        // never collapses onto an unattributable bare number unless the
        // confirmed legacy NANP fold shape applies (11-digit leading-1).
        if (n.startsWith("+") != c.startsWith("+")) {
            val plus = if (n.startsWith("+")) n else c
            val plusDigits = plus.removePrefix("+").filter { it in '0'..'9' }
            if (!(plusDigits.length == 11 && plusDigits[0] == '1')) return false
        }
        return canonicalNumber(n) == canonicalNumber(c)
    }

    /**
     * Decides about a call on [lines]: one line, or every line it may be on
     * while Android does not say which. Then the mildest answer applies.
     */
    fun decide(
        call: IncomingCall,
        config: ScreeningConfig,
        lines: Collection<String> = emptyList(),
    ): ScreeningDecision = decide(match(call, config), config.actions, lines)

    /** Applies the user's actions to an earlier [match], for example once the line is known. */
    fun decide(match: CallMatch, actions: ScreeningActions, lines: Collection<String>): ScreeningDecision =
        when (match) {
            CallMatch.None -> ScreeningDecision.AllowRing
            is CallMatch.Blocked -> ScreeningDecision.Reject(match.reason)
            is CallMatch.Rules -> lines.ifEmpty { listOf(ScreeningActions.ALL_LINES) }
                .map { strictest(it, match.rules, actions) }
                .minBy { it.first }
                .let { (action, rule) ->
                    when (action) {
                        CallAction.OFF -> ScreeningDecision.AllowRing
                        CallAction.REJECT -> ScreeningDecision.Reject(rule.reason)
                        else -> ScreeningDecision.Apply(action, rule.reason)
                    }
                }
        }

    private fun strictest(line: String, rules: List<CallRule>, actions: ScreeningActions): Pair<CallAction, CallRule> =
        rules.map { actionOn(line, it, actions) to it }.maxBy { it.first }

    /**
     * Callers on a private PBX are often plain extensions that nobody saves, so
     * "not in contacts" reaches a SIP line only through that line's own choice.
     */
    fun actionOn(line: String, rule: CallRule, actions: ScreeningActions): CallAction =
        if (rule == CallRule.NOT_CONTACT && line.startsWith("sip:")) {
            actions.choices[line]?.get(rule) ?: CallAction.OFF
        } else {
            actions.actionFor(line, rule)
        }

    /** Finds the rules that match [call], whatever the user wants done about them. */
    fun match(call: IncomingCall, config: ScreeningConfig): CallMatch {
        // Before every other rule, the block list included: a missed callback
        // from the emergency centre is worse than any unwanted call.
        // Also with screening off, when only the block list applies.
        if (call.afterEmergencyCall) return CallMatch.None

        if (call.presentation == CallerPresentation.WITHHELD) {
            return if (config.enabled) CallMatch.Rules(listOf(CallRule.HIDDEN)) else CallMatch.None
        }

        // Unknown presentation cannot be attributed: fail open.
        if (call.presentation == CallerPresentation.UNKNOWN || call.presentation == CallerPresentation.UNAVAILABLE) {
            return CallMatch.None
        }

        val normalized = normalize(call.number)
        // Null number or a lone "+" carries no digits: fail open.
        if (normalized.isEmpty()) return CallMatch.None
        val digits = normalized.removePrefix("+")

        // Per-number rules are number-certain, so they outrank the contacts
        // identity below: an explicitly blocked saved caller is rejected,
        // and deny wins over allow when a number is on both lists.
        val regionIso = call.homeCountry
        val denyMatch = config.explicitDeny.any { numbersMatch(normalized, it, regionIso) }
        if (denyMatch) return CallMatch.Blocked(RejectReason.EXPLICIT_DENY)
        if (!config.enabled) return CallMatch.None

        if (isAllowed(normalized, config, regionIso) || call.recentlyDialled) return CallMatch.None

        when (call.identity) {
            is CallerIdentity.Saved,
            CallerIdentity.ContactsUnavailable,
            CallerIdentity.LookupError -> return CallMatch.None
            CallerIdentity.Unsaved -> Unit
        }

        if (config.foreignPrefixes.any { prefix ->
                val p = normalize(prefix).removePrefix("+")
                p.isNotEmpty() && digits.startsWith(p)
            }
        ) {
            return CallMatch.Blocked(RejectReason.FOREIGN)
        }

        val scamCode = OneRingScamCodes.of(call.number, call.homeCountry)
        val country = if (config.allowedCountries.isEmpty()) null else CallerCountry.of(call.number, call.homeCountry)
        return CallMatch.Rules(
            buildList {
                // First, so that a list is the reason shown when another rule is as strict.
                addAll(call.spamLists)
                add(CallRule.NOT_CONTACT)
                if (scamCode != null && scamCode !in config.scamCodeExceptions) add(CallRule.SCAM_CODE)
                // A country that cannot be told is never a reason to act.
                if (country != null && country !in config.allowedCountries) add(CallRule.COUNTRY)
            }
        )
    }

    /** The reason shown in Recents. */
    private val CallRule.reason: RejectReason
        get() = if (isSpamList) RejectReason.SPAM_LIST else when (this) {
            CallRule.HIDDEN -> RejectReason.WITHHELD
            CallRule.SCAM_CODE -> RejectReason.SCAM_CODE
            CallRule.COUNTRY -> RejectReason.FOREIGN
            else -> RejectReason.UNKNOWN
        }

    /** True when the user put this number on the allowed list. */
    fun isAllowed(number: String, config: ScreeningConfig, regionIso: String? = null): Boolean {
        return config.explicitAllow.any { numbersMatch(number, it, regionIso) }
    }

    /**
     * SMS screening decision with per-number deny/allow and keyword rules.
     * Precedence (highest first), mirroring call [decide] wherever both
     * matchers share a rule:
     *  1. disabled/fail-open role gates → allow; with screening off the
     *     exemptions that still ring before the texts list (14) are, in the
     *     screening-on path's order: emergency sender digits (2), recently
     *     dialled (12), explicit allow (7) and the identity block (8) (#1392)
     *  2. emergency sender digits (911/112/999/000 and their +/0/1-country
     *     forms) → allow: beats EVERY rule below, withheld included
     *  3. withheld presentation → silent reject when opt-in, else allow
     *  4. unknown/unavailable presentation → fail open (allow)
     *  5. null/empty sender → fail open (allow) — reached only when the
     *     withheld rule above already allowed (blank sender + withheld
     *     presentation is the withheld decision, not fail-open)
     *  6. explicit deny (NANP-canonical, wins over allow)
     *  7. explicit allow (wins over keyword: an explicitly allowed
     *     sender is never keyword-rejected — review HOLD #498)
     *  8. saved contact / contacts-unavailable / lookup-error identity →
     *     allow, exactly like call [decide] lines: the identity block sits
     *     after explicit allow and before the keyword/rejectUnknown/foreign
     *     rules, so a saved contact rings despite rejectUnknown and foreign
     *     prefixes, and an unattributable lookup fails open instead of
     *     rejecting everyone when contacts is unreadable
     *  9. keyword rule matched against the message BODY (case-sensitive
     *     substring), never the sender digits; short-code senders (exactly
     *     5 digits) bypass keyword rules
     * 10. short codes and sender names → allow: login codes come from them
     *     and nobody saves them as contacts
     * 11. unsaved/rejectUnknown → silent reject, then foreign prefix → reject
     * 12. a sender the user dialled within [RecentlyDialled.WINDOW_MS] rings
     *     despite the rules below explicit deny (deny above already won), and
     *     while [EmergencyCallbackWindow] is open every text rings first
     * 13. otherwise → allow
     * 14. texts spam-list action (ES-SMS23), only when every rule above passed
     *     with AllowRing and [textsListAction] != null: MOVE_TO_BLOCKED →
     *     Reject(RejectReason.SPAM_LIST); Warn → AllowWarn keeping delivery
     *     (the ONE warning notice is app-side, after every gate). Existing
     *     Reject/SilentReject decisions are never weakened, and every
     *     protection above wins over it; immunities ignore the action entirely
     *     (as if null): nonphone sender (no digits or exactly-5-digit
     *     shortcode) and OTP-like body ([isOtpLikeBody])
     *
     * NANP matching reuses [canonicalNumber] (issue #36/#455): the
     * `.removePrefix("+")` calls below are no-ops with that impl and
     * keep the comparison in bare-digit space either way.
     */
    fun decideSms(
        sms: IncomingSms,
        config: SmsScreeningConfig,
        textsListAction: TextsListAction? = null,
    ): ScreeningDecision {
        // F2 texts emergency-callback protection: while the window after an
        // emergency call is open every text rings, mirroring call match()'s
        // afterEmergencyCall exemption ahead of every rule (deny included).
        if (sms.afterEmergencyCall) return ScreeningDecision.AllowRing

        // Texts-list choice is independent of the #448 SMS-screening toggle:
        // default OFF lists still do nothing, WARN/BLOCK still apply when the
        // user set them. Other SMS rules stay behind config.enabled. The
        // exemptions below mirror the screening-on path's order exactly
        // (#1392): an allowed number is delivered and announced whatever the
        // toggle, and an emergency sender rings before the list applies.
        if (!config.enabled) {
            val normalizedOff = normalize(sms.sender)
            // Emergency senders bypass every blocking rule even with screening
            // off, exactly like the check below the gate: an emergency text
            // must get through (precedence item 2, beats the list action).
            if (normalizedOff.isNotEmpty() &&
                isEmergencyDigits(normalizedOff.removePrefix("+"))
            ) {
                return ScreeningDecision.AllowRing
            }
            if (sms.recentlyDialled) return ScreeningDecision.AllowRing
            // Explicit allow rings with screening off exactly like the
            // screening-on path below: an allowed sender is never moved to
            // Blocked nor warned, whatever the toggle (#1392).
            if (normalizedOff.isNotEmpty()) {
                val canonicalOff = canonicalNumber(normalizedOff)
                val canonicalDigitsOff = canonicalOff.removePrefix("+")
                val digitsOff = normalizedOff.removePrefix("+")
                val allowMatchOff = config.explicitAllow.any {
                    val a = normalize(it)
                    if (sms.homeCountry != null) {
                        numbersMatch(normalizedOff, it, sms.homeCountry) ||
                        a.removePrefix("+") == digitsOff
                    } else {
                        canonicalNumber(a).removePrefix("+") == canonicalDigitsOff ||
                        a.removePrefix("+") == digitsOff
                    }
                }
                if (allowMatchOff) return ScreeningDecision.AllowRing
            }
            when (sms.identity) {
                is CallerIdentity.Saved,
                CallerIdentity.ContactsUnavailable,
                CallerIdentity.LookupError -> return ScreeningDecision.AllowRing
                CallerIdentity.Unsaved -> Unit
            }
            return textsListDecision(sms, textsListAction) ?: ScreeningDecision.AllowRing
        }

        // Emergency senders bypass EVERY blocking rule, withheld included: an
        // emergency text must get through even when rejectWithheld is opted in,
        // so this check deliberately sits ABOVE the withheld rule below.
        val normalizedEmergency = normalize(sms.sender)
        if (normalizedEmergency.isNotEmpty() &&
            isEmergencyDigits(normalizedEmergency.removePrefix("+"))
        ) {
            return ScreeningDecision.AllowRing
        }

        if (sms.presentation == CallerPresentation.WITHHELD) {
            return if (config.rejectWithheld) ScreeningDecision.SilentReject(RejectReason.WITHHELD)
            else ScreeningDecision.AllowRing
        }

        // Unknown/unavailable presentation fails open
        if (sms.presentation == CallerPresentation.UNKNOWN || sms.presentation == CallerPresentation.UNAVAILABLE) {
            return ScreeningDecision.AllowRing
        }

        val normalized = normalize(sms.sender)
        // Null/empty sender or lone "+" fails open. A blank sender carrying the
        // WITHHELD presentation was already decided by the withheld rule above
        // (opt-in rejects, opt-out allows), so this fail-open only sees senders
        // that are not withheld-with-opt-in.
        if (normalized.isEmpty()) return ScreeningDecision.AllowRing

        // Per-number deny wins over allow (NANP-canonical matching); #1473 repair:
        // country-aware through the shared reader when the sender carries a home country.
        val region = sms.homeCountry
        val canonical = canonicalNumber(normalized)
        val digits = normalized.removePrefix("+")
        val canonicalDigits = canonical.removePrefix("+")

        val denyMatch = config.explicitDeny.any {
            val d = normalize(it)
            if (region != null) numbersMatch(normalized, it, region) || d.removePrefix("+") == digits
            else canonicalNumber(d).removePrefix("+") == canonicalDigits ||
                d.removePrefix("+") == digits
        }
        if (denyMatch) return ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY)

        // F2 recently-dialled exemption (mirrors call decide): a sender the user
        // dialled within RecentlyDialled.WINDOW_MS rings despite the rules
        // below; explicit deny above already won.
        if (sms.recentlyDialled) return ScreeningDecision.AllowRing

        // Explicit allow outranks keyword (review HOLD #498): a sender the
        // user explicitly allowed is never keyword-rejected.
        val allowMatch = config.explicitAllow.any {
            val a = normalize(it)
            if (region != null) numbersMatch(normalized, it, region) || a.removePrefix("+") == digits
            else canonicalNumber(a).removePrefix("+") == canonicalDigits ||
            a.removePrefix("+") == digits
        }
        if (allowMatch) return ScreeningDecision.AllowRing

        // Contact identity block mirroring call decide() lines exactly: saved
        // contacts ring despite rejectUnknown/foreign, and an unattributable
        // lookup (contacts unavailable / lookup error) fails open instead of
        // rejecting everyone while contacts is unreadable. Only a confirmed
        // unsaved sender continues to the keyword/unknown/foreign rules.
        when (sms.identity) {
            is CallerIdentity.Saved -> return ScreeningDecision.AllowRing
            CallerIdentity.ContactsUnavailable,
            CallerIdentity.LookupError -> return ScreeningDecision.AllowRing
            CallerIdentity.Unsaved -> Unit
        }

        // Keyword rule check (below explicit allow and the identity block,
        // above rejectUnknown). The pattern matches the message BODY as a
        // case-sensitive substring — never the sender digits.
        // Short codes (5 digits) bypass keyword matching
        val isShortCode = normalized.length == 5 && normalized.all { it in '0'..'9' }
        if (!isShortCode) {
            for (rule in config.keywordRules) {
                val parts = rule.split("|")
                if (parts.size == 2) {
                    val pattern = parts[0].trim()
                    val action = parts[1].trim()
                    if (pattern.isNotEmpty() && sms.body.contains(pattern)) {
                        return when (action) {
                            "silent_reject" -> ScreeningDecision.SilentReject(RejectReason.UNKNOWN)
                            "reject_to_folder" -> ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY)
                            else -> ScreeningDecision.AllowRing
                        }
                    }
                }
            }
        }

        if (isShortCodeOrName(sms.sender, normalized)) return ScreeningDecision.AllowRing

        if (config.rejectUnknown) return ScreeningDecision.SilentReject(RejectReason.UNKNOWN)

        // Foreign prefix (after higher rules pass)
        if (config.foreignPrefixes.any { prefix ->
            val p = normalize(prefix).removePrefix("+")
            p.isNotEmpty() && digits.startsWith(p)
        }) {
            return ScreeningDecision.Reject(RejectReason.FOREIGN)
        }

        // Texts spam-list action (ES-SMS23): every existing rule above passed
        // with AllowRing. Ignored entirely (as if null) under the ES-SMS23
        // immunities: nonphone sender (no digits or exactly-5-digit shortcode),
        // OTP-like body; emergency sender digits already bypassed above and the
        // emergency-callback window rings first.
        return textsListDecision(sms, textsListAction) ?: ScreeningDecision.AllowRing
    }

    private fun textsListDecision(
        sms: IncomingSms,
        textsListAction: TextsListAction?,
    ): ScreeningDecision? {
        if (textsListAction == null || textsListActionIgnored(sms)) return null
        if (textsListAction == TextsListAction.MoveToBlocked) {
            return ScreeningDecision.Reject(RejectReason.SPAM_LIST)
        }
        // Warn: delivered normally AND the ONE warning notice app-side;
        // AllowWarn marks the actual positive warning decision so the
        // notice fires only after every gate (protections stay AllowRing).
        return ScreeningDecision.AllowWarn()
    }

    /** A short code (3 to 8 digits, never with `+`) or a name such as `Auth0`: not a phone number. */
    private fun isShortCodeOrName(sender: String?, normalized: String): Boolean =
        sender.orEmpty().any(Char::isLetter) || (normalized.length in 3..8 && !normalized.startsWith("+"))

    /**
     * Emergency-sender digit test: the bare emergency cores 911/112/999/000
     * plus their dialing variants — a leading '+' was already stripped by the
     * caller, a leading '0' (0911/0112) and a leading NANP country code '1'
     * (+1911/+1999, i.e. 1 followed by the core) fold onto the same core.
     * Digits-only comparison after [normalize]: formatting never hides an
     * emergency sender, and nothing longer that merely starts with a core
     * (a 10-digit number beginning 911…) matches.
     */
    private fun isEmergencyDigits(digits: String): Boolean {
        if (digits.isEmpty()) return false
        val cores = setOf("911", "112", "999", "000")
        if (digits in cores) return true
        val stripped = digits.trimStart('0')
        if (stripped in cores) return true
        if (stripped.length > 3 && stripped.startsWith("1") &&
            stripped.substring(1) in cores
        ) {
            return true
        }
        return false
    }

    /**
     * ES-SMS23 immunity gate: true when the texts spam-list action must be
     * ignored entirely (as if null) for this SMS — nonphone sender or
     * OTP-like body. Emergency sender digits already bypassed earlier, and
     * the emergency-callback window rings before every rule.
     */
    private fun textsListActionIgnored(sms: IncomingSms): Boolean =
        senderNotPhone(sms.sender) || isOtpLikeBody(sms.body)

    /**
     * Nonphone sender, digits-only test (ES-SMS23 immunity): sender has no
     * digits, or sender is exactly 5 digits (shortcode). Canonical
     * international-digits semantics are deliberately NOT reused here.
     */
    private fun senderNotPhone(sender: String?): Boolean {
        val digits = sender?.filter { it in '0'..'9' }.orEmpty()
        return digits.isEmpty() || digits.length == 5
    }

    /**
     * OTP-like message-body detector (pure, ES-SMS23 immunity): the list
     * action is ignored when the body matches either pattern: a code word,
     * then up to three connector words, then up to 24 punctuation separators,
     * then a 4-8 digit run; or a 4-8 digit run, up to three connector words,
     * up to 8 punctuation separators, then a code word. The body is read only
     * here and never exposed by any result.
     */
    private fun isOtpLikeBody(body: String): Boolean =
        OTP_WORD_THEN_DIGITS.containsMatchIn(body) || DIGITS_THEN_OTP_WORD.containsMatchIn(body)

    private const val OTP_WORDS = "(?:code|otp|pin|passcode|verification|verify|codigo|código|clave|verificacion|verificación|nip|bestaetigung|bestätigung|verifizierung|codice|verifica|senha|verificatie|kod|kód|koodi|kod|код|認証|コード|验证码|驗證碼|인증|رمز|bestätigungscode|bestaetigungscode)"
    private const val OTP_CONNECTORS = "(?:is|was|for|your|the|a|to|here|es|de|la|el|le|est|ist|il|è|e|code|otp|pin|passcode|verification|verify|codigo|código|clave|verificacion|verificación|nip|bestaetigung|bestätigung|verifizierung|codice|verifica|senha|verificatie|kod|kód|koodi|код|認証|コード|验证码|驗證碼|인증|رمز|bestätigungscode|bestaetigungscode)"
    // Ordinary words require Unicode letter/digit boundaries. CJK and Arabic
    // tokens are also allowed within naturally unspaced script text.
    private const val OTP_WORD = "(?:(?<![\\p{L}\\p{N}_])$OTP_WORDS(?![\\p{L}\\p{N}_])|認証コード|認証|コード|验证码|驗證碼|인증|رمز)"
    private const val OTP_CONNECTOR = "(?:(?<![\\p{L}\\p{N}_])$OTP_CONNECTORS(?![\\p{L}\\p{N}_])|認証コード|認証|コード|验证码|驗證碼|인증|رمز)"
    private const val OTP_DIGITS = "(?<!\\d)\\d{4,8}(?!\\d)"
    private val OTP_WORD_THEN_DIGITS =
        Regex("(?iu)$OTP_WORD(?:[\\s:.\\-]+$OTP_CONNECTOR){0,3}[\\s:.\\-]{0,24}$OTP_DIGITS")
    private val DIGITS_THEN_OTP_WORD =
        Regex("(?iu)$OTP_DIGITS(?:[\\s:.\\-]+$OTP_CONNECTOR){0,3}[\\s:.\\-]{0,8}$OTP_WORD")
}

/**
 * Applies the role and deadline gates around [ScreeningRules.decide].
 * Role is checked both before and after the lookup: losing it mid-lookup
 * abandons (fails open, never rejects). The deadline is inclusive: reaching
 * the budget fails open.
 */
class ScreeningEvaluator(
    private val config: ScreeningConfig,
    private val roleHeld: () -> Boolean,
    private val clockMs: () -> Long,
    private val budgetMs: Long = DEFAULT_BUDGET_MS,
) {
    fun evaluate(call: IncomingCall): ScreeningDecision {
        if (!roleHeld()) return ScreeningDecision.Abandon
        val start = clockMs()
        val decision = ScreeningRules.decide(call, config)
        if (!roleHeld()) return ScreeningDecision.Abandon
        val elapsed = clockMs() - start
        return if (elapsed >= budgetMs) ScreeningDecision.AllowRing else decision
    }

    companion object {
        const val DEFAULT_BUDGET_MS: Long = 500L
    }
}
