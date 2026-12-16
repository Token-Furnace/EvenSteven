package org.evensteven.phone.screening

/**
 * Configurable, pure Kotlin call-screening rules (Issue #36, corrected policy).
 *
 * No Android dependencies; nothing is activated and no permission is requested.
 *
 * Documented precedence (highest first):
 *  1. screening role not held (start or mid-lookup) -> abandon (fail open:
 *     never respond, so Telecom lets the call proceed)
 *  2. feature disabled -> allow (ring)
 *  3. withheld presentation -> silent reject only when opt-in, else allow
 *  4. unknown presentation -> allow (fail open)
 *  5. null number or a lone "+" -> allow (fail open: unattributable)
 *  6. saved contact -> allow ("allow wins conflict": a saved caller rings even
 *     if the number is also in the deny list)
 *  7. contact lookup missing/error -> allow (fail open)
 *  8. explicit deny (normalized digits) -> reject; deny is reversible: it is a
 *     pure per-evaluation outcome, never cached, so a later allow signal wins
 *  9. unsaved/unknown -> silent reject only when explicitly opted in
 * 10. foreign prefix -> reject
 * 11. otherwise -> allow (ring)
 * 12. evaluation deadline reached (elapsed >= budget) -> allow (fail open)
 */
data class ScreeningConfig(
    val enabled: Boolean = false,
    val rejectUnknown: Boolean = false,
    val rejectWithheld: Boolean = false,
    val foreignPrefixes: Set<String> = emptySet(),
    val explicitDeny: Set<String> = emptySet(),
)

enum class CallerPresentation { ALLOWED, WITHHELD, UNKNOWN, UNAVAILABLE }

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
)

enum class RejectReason { EXPLICIT_DENY, UNKNOWN, WITHHELD, FOREIGN }

sealed interface ScreeningDecision {
    data object AllowRing : ScreeningDecision
    data class SilentReject(val reason: RejectReason) : ScreeningDecision
    data class Reject(val reason: RejectReason) : ScreeningDecision
    data object Abandon : ScreeningDecision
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

    fun decide(call: IncomingCall, config: ScreeningConfig): ScreeningDecision {
        if (!config.enabled) return ScreeningDecision.AllowRing

        if (call.presentation == CallerPresentation.WITHHELD) {
            return if (config.rejectWithheld) ScreeningDecision.SilentReject(RejectReason.WITHHELD)
            else ScreeningDecision.AllowRing
        }

        // Unknown presentation cannot be attributed: fail open.
        if (call.presentation == CallerPresentation.UNKNOWN || call.presentation == CallerPresentation.UNAVAILABLE) {
            return ScreeningDecision.AllowRing
        }

        val normalized = normalize(call.number)
        // Null number or a lone "+" carries no digits: fail open.
        if (normalized.isEmpty()) return ScreeningDecision.AllowRing
        val digits = normalized.removePrefix("+")

        when (call.identity) {
            is CallerIdentity.Saved -> return ScreeningDecision.AllowRing
            CallerIdentity.ContactsUnavailable,
            CallerIdentity.LookupError -> return ScreeningDecision.AllowRing
            CallerIdentity.Unsaved -> Unit
        }

        val denyMatch = config.explicitDeny.any { normalize(it).removePrefix("+") == digits }
        if (denyMatch) return ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY)

        if (config.rejectUnknown) return ScreeningDecision.SilentReject(RejectReason.UNKNOWN)

        if (config.foreignPrefixes.any { prefix ->
                val p = prefix.trim().removePrefix("+")
                p.isNotEmpty() && digits.startsWith(p)
            }
        ) {
            return ScreeningDecision.Reject(RejectReason.FOREIGN)
        }

        return ScreeningDecision.AllowRing
    }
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
