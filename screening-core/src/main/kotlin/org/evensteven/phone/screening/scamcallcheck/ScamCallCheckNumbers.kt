package org.evensteven.phone.screening.scamcallcheck

import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.screening.CountryPhoneReader
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.ScreeningRules
import org.evensteven.phone.screening.SipCaller

/**
 * Shared number-classification eligibility for the ScamCallCheck lookup
 * engine and the Report action slice (ES-PEI23).
 *
 * One source of truth: the Report slice imports these utils instead of
 * duplicating classification. DISABLED-for classes there are identical to
 * the lookup skip classes below.
 *
 * Pure Kotlin, no Android deps, JVM-testable.
 */
enum class ScamCallCheckSkip {
    /** Emergency-callback window open: every caller rings for a while. */
    AFTER_EMERGENCY_CALL,
    /** Presentation withheld, or a SIP caller hiding behind anonymous.invalid. */
    WITHHELD_OR_ANONYMOUS,
    /** Presentation unknown/unavailable: the call cannot be attributed. */
    UNATTRIBUTABLE_PRESENTATION,
    /**
     * Emergency digits: global cores 911/112/999/000 and dialing variants,
     * known local cores of the caller's country (CL 133/131, CO 123, …) and,
     * fail-safe, unknown locales' core-shaped digits (review #1180 gap5).
     */
    EMERGENCY,
    /** Telecom-resolved saved contact. */
    SAVED_CONTACT,
    /** Contact lookup missing/error: unattributable, fail open. */
    UNVERIFIED_CONTACT,
    /** Number on the user's explicit allow list. */
    ALLOWED_NUMBER,
    /**
     * Locally blocked (user block list) or on a subscribed spam list: refused
     * locally, so its digits never leave even under Warn lookup consent.
     */
    BLOCKED_SPAM_LIST,
    /** Non-dialable / short / invalid formats. */
    INELIGIBLE_NUMBER,
}

/** The caller as the lookup eligibility rules see it (mirrors IncomingCall fields). */
data class ScamCallCheckCaller(
    val number: String?,
    val presentation: CallerPresentation = CallerPresentation.ALLOWED,
    val identity: CallerIdentity = CallerIdentity.Unsaved,
    val homeCountry: String? = null,
    /** True while [org.evensteven.phone.screening.EmergencyCallbackWindow] is open. */
    val afterEmergencyCall: Boolean = false,
    /** SIP From address user part when the call is SIP; null otherwise. */
    val sipAddress: String? = null,
    /**
     * [CallRule.spamList] of every subscribed list that names this number
     * (mirrors [IncomingCall.spamLists]); non-empty means spam-listed.
     */
    val spamLists: List<CallRule> = emptyList(),
) {
    /** SIP callers hiding behind RFC 3323 anonymity are withheld-class. */
    val sipHidden: Boolean get() = sipAddress?.let(SipCaller::isAnonymous) == true
}

object ScamCallCheckNumbers {

    /**
     * Canonical international digits, E.164: country code included, digits
     * only, no '+', no formatting. null when the number cannot be read as a
     * dialable international number at all.
     *
     * Shared by the lookup digits (path segment) and the Report action
     * template https://scamcallcheck.com/number/{canonical international digits}#report .
     */
    fun canonicalInternationalDigits(number: String?, homeCountry: String?): String? {
        // RAW GUARD before any digit stripping (ES-PEI23 live-proof requirement):
        // raw caller/sender letters, #, *, pause/wait p/w/, must never be
        // silently transformed into a different dialable number - reject
        // ineligible fail-closed per class, for BOTH the lookup digits and the
        // report-template construction that share this util.
        if (rawBlocked(number)) return null
        val international = CallerCountry.internationalDigits(number, homeCountry) ?: return null
        // Expanding local identity matching must not enable new requests (#1458).
        val text = ScreeningRules.normalize(number)
        if (!text.startsWith("+") && !lookupForm(text, homeCountry?.uppercase(), international)) return null
        // Provider contract: Digits-only canonical E.164 number, including
        // country code, pattern ^[0-9]{8,15}$ (OpenAPI /api/number/{e164}).
        if (international.length !in 8..15) return null
        if (!international.all { it in '0'..'9' }) return null
        return international
    }

    /** Only formats already eligible for lookup before the local reader was extended. */
    private fun lookupForm(text: String, iso: String?, digits: String): Boolean {
        if (iso == null) return text == digits && digits.startsWith("1")
        if (CallerCountry.callingCode(iso) == "1") return true
        if (text.startsWith("00")) return text.drop(2) == digits
        if (text.startsWith("810") && iso in setOf("KZ", "RU")) return false
        return when (iso) {
            "IN" -> text.startsWith("0")
            "KZ" -> !text.startsWith("8")
            "GB", "IE", "DE", "FR", "AU", "JP", "ZA", "NG", "NL", "TR", "PH", "PY",
            "RU", "IT", "BR", "CN", "MX", "DK", "NO", "SG", "CO", "CL" ->
                !CountryPhoneReader.explicitInternational(text, iso)
            else -> false
        }
    }

    /**
     * Lookup digits exactly as sent: canonical E.164 digits including country
     * code, digits only, no '+'. null when ineligible.
     */
    fun lookupDigits(number: String?, homeCountry: String?): String? =
        canonicalInternationalDigits(number, homeCountry)

    /**
     * Raw allowlist shared by this lookup guard and the app report guard
     * (ScamCallCheck.isNonDialable). Only
     * legitimate dialing characters pass untouched: ASCII digits, space,
     * '-', '.', '(', ')', and a single leading '+' (leading spaces may
     * precede it; an inner or repeated '+' rejects). Every other character -
     * letters, pause/wait, URI/query punctuation, quotes, brackets, backslash,
     * controls (tab/NUL/newline) and non-ASCII - rejects fail-closed BEFORE
     * any trim or normalization can collapse it into digits.
     */
    fun hasDialableCharacters(raw: String): Boolean {
        val firstNonSpace = raw.indexOfFirst { it != ' ' }
        for ((index, ch) in raw.withIndex()) {
            val allowed = when {
                ch in '0'..'9' || ch == ' ' || ch == '-' || ch == '.' ||
                    ch == '(' || ch == ')' -> true
                ch == '+' -> index == firstNonSpace
                else -> false
            }
            if (!allowed) return false
        }
        return true
    }

    /**
     * Raw allowlist guard before normalization: only legitimate dialing
     * characters pass; such a caller/sender is ineligible fail-closed.
     */
    private fun rawBlocked(number: String?): Boolean =
        number != null && !hasDialableCharacters(number)

    /**
     * The skip matrix, pure code (ES-PEI23 ENGINE spec line 11).
     *
     * Precedence (first match wins), fail-open throughout: every skip leaves
     * the call ringing exactly as screening decided it; the lookup simply does
     * not start.
     */
    fun skip(caller: ScamCallCheckCaller, screeningConfig: ScreeningConfig? = null): ScamCallCheckSkip? {
        if (caller.afterEmergencyCall) return ScamCallCheckSkip.AFTER_EMERGENCY_CALL

        val hidden = caller.presentation == CallerPresentation.WITHHELD || caller.sipHidden
        if (hidden) return ScamCallCheckSkip.WITHHELD_OR_ANONYMOUS

        if (caller.presentation == CallerPresentation.UNKNOWN ||
            caller.presentation == CallerPresentation.UNAVAILABLE
        ) {
            return ScamCallCheckSkip.UNATTRIBUTABLE_PRESENTATION
        }

        val normalized = ScreeningRules.normalize(caller.number)
        val digits = normalized.removePrefix("+")
        if (digits.isNotEmpty() &&
            ScamCallCheckEmergency.isProtectedEmergencyDigits(digits, caller.homeCountry)
        ) {
            return ScamCallCheckSkip.EMERGENCY
        }

        // ES-PEI23 obs3 (review gap4): locally blocked callers are refused on
        // every line and deny wins over an explicit allow and over a saved
        // contact, so their digits never leave even under Warn lookup consent -
        // zero lookup, zero transport, checked before any lookup start. The
        // emergency/withheld/unattributable classes above stay intact.
        if (locallyBlocked(caller, screeningConfig)) return ScamCallCheckSkip.BLOCKED_SPAM_LIST

        when (caller.identity) {
            is CallerIdentity.Saved -> return ScamCallCheckSkip.SAVED_CONTACT
            CallerIdentity.ContactsUnavailable,
            CallerIdentity.LookupError -> return ScamCallCheckSkip.UNVERIFIED_CONTACT
            CallerIdentity.Unsaved -> Unit
        }

        val config = screeningConfig
        if (config != null && caller.number != null) {
            val allowMatch = protectedByList(caller, config.explicitAllow)
            if (allowMatch) return ScamCallCheckSkip.ALLOWED_NUMBER
        }

        // ES-PEI23 obs3 (review gap4): a caller on a subscribed spam list is
        // refused locally by screening; its digits never leave even under Warn
        // lookup consent - zero lookup, zero transport, before any lookup
        // start. Saved/allowed/unverified classes above stay intact (screening
        // lets them ring ahead of the spam lists).
        if (caller.spamLists.isNotEmpty()) return ScamCallCheckSkip.BLOCKED_SPAM_LIST

        val canonical = canonicalInternationalDigits(caller.number, caller.homeCountry)
        if (canonical == null) return ScamCallCheckSkip.INELIGIBLE_NUMBER
        if (!dialableShape(canonical)) return ScamCallCheckSkip.INELIGIBLE_NUMBER
        return null // eligible
    }

    /**
     * The user's own block list (ES-PEI23 obs3, review gap4): the same
     * country-aware equality as the screening deny rule, so a blocked caller
     * is refused locally whatever the lookup consent says. An empty or
     * unattributable number never matches (fail open, mirroring screening).
     * Public so the fetch-time recheck revalidates the live deny state.
     */
    fun locallyBlocked(caller: ScamCallCheckCaller, config: ScreeningConfig?): Boolean {
        return config != null && protectedByList(caller, config.explicitDeny)
    }

    // Tightening identity must never disclose a number previously exempt
    // from lookup. The old comparison is only a veto on remote disclosure.
    private fun protectedByList(caller: ScamCallCheckCaller, entries: Set<String>): Boolean {
        val number = caller.number ?: return false
        val legacy = ScreeningRules.canonicalNumber(ScreeningRules.normalize(number))
        if (legacy.isEmpty()) return false
        return entries.any {
            ScreeningRules.numbersMatch(number, it, caller.homeCountry) ||
                ScreeningRules.canonicalNumber(ScreeningRules.normalize(it)) == legacy
        }
    }

    /**
     * Shape-only validity where the phone knows the country's numbering plan.
     * Countries without an encoded pattern cannot be told: prefix/length
     * alone never proves dialability, so they stay eligible (the provider's
     * 400 answers uncanonical numbers) instead of fail-closed guessing.
     *
     * Shared toll-free (NPA 800/833/844/855/866/877/888) belongs to no single
     * country, so countryForInternationalDigits is null for it; the scoped
     * NPA list decides eligibility without it. NANP shape is still enforced:
     * eleven digits, NPA and exchange each starting 2-9 (exchange first digit
     * 2-9 rejects invalid exchanges such as 014). Scoped-list validation is
     * preserved: only these NPAs, never attributed to a country.
     */
    private fun dialableShape(canonical: String): Boolean {
        if (CallerCountry.isSharedTollFree(canonical)) return true
        val country = CallerCountry.countryForInternationalDigits(canonical) ?: return false
        return when (country) {
            "US", "CA", "CL", "CO", "PY" -> CallerCountry.isValidForCountry(canonical, country)
            else -> true
        }
    }
}
