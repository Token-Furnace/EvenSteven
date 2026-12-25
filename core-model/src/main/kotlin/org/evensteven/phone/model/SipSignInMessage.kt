package org.evensteven.phone.model

/**
 * #864 part 1: SIP sign-in messages. What the app may honestly say when a
 * dial was refused because its SIP account never signed in.
 *
 * The factory is engine-neutral and pure (no Android types): both engines
 * publish structured fields on [AccountStatus]; anything else falls back to
 * the legacy detail prefix `SIP <code> <phrase>` that [registrationFailureDetail]
 * has always published.
 */
enum class SipSignInKind {
    /** The server refused the sign-in and said why: main line carries its words. */
    REFUSED_WITH_REASON,
    /** The server refused the sign-in but gave no usable words. */
    REFUSED_NO_REASON,
    /** The server never answered the sign-in attempt. */
    NO_ANSWER,
    /** The device has no internet, so the sign-in could not happen. */
    NO_INTERNET,
}

/** One sign-in failure message, ready to render. [meaningCode] carries the SIP
 * code only when its meaning line exists (401/403/404/503), else null. */
data class SipSignInMessage(
    val kind: SipSignInKind,
    val sipCode: Int?,
    val serverPhrase: String?,
    val technicalDetail: String?,
    val meaningCode: Int?,
)

/** Everything the factory needs to decide one message. [structuredCode]/
 * [structuredPhrase]/[authSent] come from the engine's structured fields; the
 * rest is the legacy detail plus a fresh connectivity read at dial time. */
data class SipSignInInput(
    val state: RegistrationState,
    val detail: String = "",
    val structuredCode: Int? = null,
    val structuredPhrase: String? = null,
    val authSent: Boolean = false,
    val hasInternet: Boolean = true,
    val internetDetail: String? = null,
)

/** A captured sign-in failure: the message plus the facts taken at dial time. */
data class SipSignInFailure(
    val message: SipSignInMessage,
    val facts: FailedCallFacts,
    val atMs: Long,
    val accountId: String,
)

object SipSignInMessageFactory {

    /** Exact suffix the Linphone gate appends for the #365 remedy; its presence
     * means the legacy remedy UI owns the card, never the sign-in message. */
    private const val TAILSCALE_REMEDY_SUFFIX =
        " (Enable Route via built-in Tailscale for this account)"

    private val MEANING_CODES = setOf(401, 403, 404, 503)

    /** `password=<value>` / `password: <value>` shapes in a technical detail. */
    private val SECRET_ASSIGNMENT = Regex("password\\s*[:=]", RegexOption.IGNORE_CASE)

    /**
     * Decides the sign-in message for one registration state. null means "say
     * nothing": not an ERROR state, a first 401/407-style challenge before any
     * login was sent, or the legacy Tailscale remedy detail whose remedy UI
     * must keep working.
     */
    fun messageFor(input: SipSignInInput): SipSignInMessage? {
        if (input.state != RegistrationState.ERROR) return null
        val detail = input.detail ?: ""
        if (detail.endsWith(TAILSCALE_REMEDY_SUFFIX)) return null
        val detailStripped = detail.removeSuffix(TAILSCALE_REMEDY_SUFFIX)
        val phraseStripped = input.structuredPhrase?.removeSuffix(TAILSCALE_REMEDY_SUFFIX)

        // Structured engine fields first; else the legacy detail prefix.
        val code: Int?
        val phrase: String?
        if (input.structuredCode != null) {
            code = input.structuredCode
            phrase = phraseStripped
        } else {
            val parsed = parseDetail(detailStripped)
            code = parsed.first
            phrase = parsed.second
        }
        // A first authentication challenge (401 UAS, 407 proxy) is normal until
        // the login was sent; only a refusal after that is a sign-in failure.
        if ((code == 401 || code == 407) && !input.authSent) return null

        // The server's reason phrase is shown EXACTLY as sent, whatever words
        // it contains — "Wrong password" is the server's wording, not a
        // secret (#864 session correction). Only a technical detail shaped
        // like a header dump / credential assignment is dropped: an actual
        // Authorization header value or password must never be shown.
        val secretShaped = { text: String? ->
            text != null && (text.contains("authorization:", ignoreCase = true) ||
                SECRET_ASSIGNMENT.containsMatchIn(text))
        }

        if (code != null && code in 400..699) {
            val phraseSafe = phrase
            if (phrase.equals("io error", ignoreCase = true) || phrase.equals("timeout", ignoreCase = true)) {
                // Transport-shaped words, not a refusal: the server never
                // answered — and when the phone has no internet, that is
                // the cause (#864 "No internet" row, observed on emu5500
                // in airplane mode: Linphone synthesizes this shape).
                val noInternet = input.hasInternet == false
                val technical = if (noInternet) {
                    (input.internetDetail?.takeIf { it.isNotBlank() } ?: detailStripped)
                        .takeIf { !secretShaped(it) }
                } else {
                    detailStripped.takeIf { !secretShaped(detailStripped) }
                }
                return SipSignInMessage(
                    kind = if (noInternet) SipSignInKind.NO_INTERNET else SipSignInKind.NO_ANSWER,
                    sipCode = code,
                    serverPhrase = null,
                    technicalDetail = technical,
                    meaningCode = null,
                )
            }
            val blank = phraseSafe.isNullOrBlank()
            val serverPhrase = if (blank) null else phraseSafe
            return SipSignInMessage(
                kind = if (blank) SipSignInKind.REFUSED_NO_REASON else SipSignInKind.REFUSED_WITH_REASON,
                sipCode = code,
                serverPhrase = serverPhrase,
                technicalDetail = null,
                meaningCode = if (code in MEANING_CODES) code else null,
            )
        }

        // No usable SIP code: was there internet at all?
        val technical: String? = when {
            input.hasInternet == false -> {
                val fromInternet = input.internetDetail?.takeIf { it.isNotBlank() }
                    ?: detailStripped.takeIf { it.isNotBlank() }
                fromInternet?.takeIf { !secretShaped(fromInternet) }
            }
            else -> detailStripped.takeIf { it.isNotBlank() }?.takeIf { !secretShaped(detailStripped) }
        }
        val kind = if (input.hasInternet == false) SipSignInKind.NO_INTERNET else SipSignInKind.NO_ANSWER
        return SipSignInMessage(
            kind = kind,
            sipCode = code,
            serverPhrase = null,
            technicalDetail = technical,
            meaningCode = null,
        )
    }

    /**
     * Parses the legacy detail prefix `SIP <code> <phrase>` that registration
     * failures have always published. Returns (null, null) when the detail does
     * not start with that prefix; the phrase is null when absent or blank.
     */
    fun parseDetail(detail: String?): Pair<Int?, String?> {
        val text = detail?.trim().orEmpty()
        // Legacy prefix "SIP <code> <phrase>", or the bare native shape
        // "<code> <phrase>" baresip bevent texts carry (e.g. "403 Forbidden",
        // bare "503"). A bare leading number only parses in 400..699, so
        // errno-shaped text ("110 Connection timed out") never becomes a code.
        val rest = text.removePrefix("SIP ").trimStart()
        val bare = !text.startsWith("SIP ")
        val digits = rest.takeWhile { it.isDigit() }
        if (digits.isEmpty()) return null to null
        val code = digits.toIntOrNull() ?: return null to null
        if (bare && code !in 400..699) return null to null
        val phrase = rest.substring(digits.length).trim().takeIf { it.isNotBlank() }
        return code to phrase
    }
}
