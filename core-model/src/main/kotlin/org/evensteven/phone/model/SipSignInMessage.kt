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
    /** The line's own SIP address is not valid; no server was contacted (#864
     * session carve-out, Shri approved). Never "The server didn't answer". */
    LOCAL_INVALID_ADDRESS,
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

/** The app's own hint the engine appends to a registration detail (#365). */
private const val TAILSCALE_REMEDY_SUFFIX =
    " (Enable Route via built-in Tailscale for this account)"

/**
 * True for a code and phrase the library made up because no response came (RFC 3261
 * section 8.1.3.1: a transport error or timeout counts as 503 or 408). Liblinphone
 * gives a real 503 the same reason value, so the only mark is the whole fixed phrase:
 * 503 "io error", 408 "timeout". A server writes "Service Unavailable" or "Request
 * Timeout" (21.4.9, 21.5.4). Case is ignored; only our own hint may follow.
 */
fun isMadeUpSip(code: Int?, phrase: String?): Boolean {
    val words = phrase?.removeSuffix(TAILSCALE_REMEDY_SUFFIX)?.trim()
    return (code == 503 && words.equals("io error", ignoreCase = true)) ||
        (code == 408 && words.equals("timeout", ignoreCase = true))
}

/** [detail] as it may be shown: without the made-up code and phrase. Logs keep the raw value. */
fun withoutInventedSip(detail: String): String {
    if (!detail.startsWith("SIP ")) return detail
    val (code, phrase) = SipSignInMessageFactory.parseDetail(detail)
    if (!isMadeUpSip(code, phrase)) return detail
    return if (detail.endsWith(TAILSCALE_REMEDY_SUFFIX)) TAILSCALE_REMEDY_SUFFIX.trim() else ""
}

object SipSignInMessageFactory {

    private val MEANING_CODES = setOf(401, 403, 404, 503)

    /** Exact refusal detail published when the line's own SIP address is not
     * valid and no server was contacted (#864 session carve-out, Shri
     * approved): account setup cannot build the identity/server address, and
     * the route gate refuses a refused route / IPv6-literal route. */
    private const val INVALID_SIP_ADDRESS_DETAIL = "Invalid SIP address"

    /**
     * Decides the sign-in message for one registration state. null means "say
     * nothing": not an ERROR state, a first 401/407-style challenge before any
     * login was sent, the legacy Tailscale remedy detail whose remedy UI must
     * keep working, or a local setup/config refusal where no server was asked
     * (#1235 review finding 2) so the existing error/config UI text stays.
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

        // The server's reason words are cleaned and capped FIRST, before any
        // other use (#1235 review finding 1): control characters collapse to
        // spaces, the line is trimmed and capped at 120 code points, so
        // header-shaped line breaks or a very long line can never reach the
        // UI shaped like a password or header. Benign wording stays verbatim:
        // "Wrong password" is the server's own wording, not a secret (#864
        // session correction). Words shaped like a credential or an
        // Authorization header are dropped, exactly like a technical detail
        // shaped the same way.
        val words = phrase?.let { ProviderWords.bound(it) }

        if (code != null && code in 400..699) {
            if (isMadeUpSip(code, words)) {
                // Transport-shaped words, not a refusal: the server never
                // answered — and when the phone has no internet, that is
                // the cause (#864 "No internet" row, observed on emu5500
                // in airplane mode: Linphone synthesizes this shape).
                val noInternet = input.hasInternet == false
                // No response came: the made-up code and phrase are never shown.
                val technical = input.internetDetail
                    ?.takeIf { noInternet && it.isNotBlank() && !ProviderWords.secretShaped(it) }
                return SipSignInMessage(
                    kind = if (noInternet) SipSignInKind.NO_INTERNET else SipSignInKind.NO_ANSWER,
                    sipCode = code,
                    serverPhrase = null,
                    technicalDetail = technical,
                    meaningCode = null,
                )
            }
            // Blank after the bound, or credential/header-shaped words: no
            // usable words, so the REFUSED_NO_REASON row as today, with the
            // code and its meaning kept; otherwise the bound words verbatim.
            val blank = words.isNullOrBlank()
            val credentialShaped = ProviderWords.secretShaped(words)
            val usable = !blank && !credentialShaped
            val serverPhrase = if (usable) words else null
            return SipSignInMessage(
                kind = if (usable) SipSignInKind.REFUSED_WITH_REASON else SipSignInKind.REFUSED_NO_REASON,
                sipCode = code,
                serverPhrase = serverPhrase,
                technicalDetail = null,
                meaningCode = if (code in MEANING_CODES) code else null,
            )
        }

        // No usable SIP code.
        // #864 session carve-out (Shri approved): the line's own SIP address is
        // not valid and no server was contacted (account setup cannot build
        // the identity/server address; the route gate refuses a refused route /
        // IPv6-literal route). A distinct local
        // kind, never "The server didn't answer": the engine's own text is
        // carried verbatim for the small line, no code and no meaning line.
        if (code == null && detailStripped == INVALID_SIP_ADDRESS_DETAIL) {
            return SipSignInMessage(
                kind = SipSignInKind.LOCAL_INVALID_ADDRESS,
                sipCode = null,
                serverPhrase = null,
                technicalDetail = INVALID_SIP_ADDRESS_DETAIL,
                meaningCode = null,
            )
        }

        // No usable SIP code: was there internet at all?
        if (input.hasInternet == false) {
            val fromInternet = input.internetDetail?.takeIf { it.isNotBlank() }
                ?: detailStripped.takeIf { it.isNotBlank() }
            val technical = fromInternet?.takeIf { !ProviderWords.secretShaped(fromInternet) }
            return SipSignInMessage(
                kind = SipSignInKind.NO_INTERNET,
                sipCode = code,
                serverPhrase = null,
                technicalDetail = technical,
                meaningCode = null,
            )
        }

        // Transport-shaped failures — server/transport never answered — keep
        // the no-answer row below exactly as today (Connection timed out,
        // connection lost, io-error-shaped without a code, dns/network-shaped).
        // A local setup/config refusal where no server was asked (route, TLS,
        // capability, engine init) says nothing so the existing error/config UI
        // text stays (#1235 review finding 2); any other no-code detail keeps
        // today's row unchanged.
        if (!transportShapedDetail(detailStripped) && localSetupRefusal(detailStripped)) return null

        val technical = detailStripped.takeIf { it.isNotBlank() }
            ?.takeIf { !ProviderWords.secretShaped(detailStripped) }
        return SipSignInMessage(
            kind = SipSignInKind.NO_ANSWER,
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
        // "<code> <phrase>" a native event text carries (e.g. "403 Forbidden",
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

    /**
     * True when the failure detail is transport-shaped: the server/transport
     * never answered (Connection timed out, connection lost, io-error-shaped
     * without a SIP code, dns/network-shaped). These keep the no-answer row.
     */
    private fun transportShapedDetail(detail: String): Boolean {
        val text = detail.lowercase()
        return TRANSPORT_MARKERS.any { text.contains(it) }
    }

    /**
     * True when the failure detail is a local setup/config refusal where no
     * server was asked (wrong route, TLS/capability setup, engine init): the
     * sign-in message says nothing so the existing error/config UI text stays
     * (#1235 review finding 2). Transport-shaped details are never refusals.
     */
    private fun localSetupRefusal(detail: String): Boolean {
        val text = detail.lowercase()
        return CONFIG_MARKERS.any { text.contains(it) }
    }

    private val TRANSPORT_MARKERS = listOf(
        "timed out", "timeout", "connection lost", "connection refused",
        "connection reset", "connection closed", "closed by remote",
        "closed by peer", "remote closed", "broken pipe", "reset by peer",
        "no route to host", "eof", "io error", "dns", "network",
        "unreachable", "shutdown",
    )

    private val CONFIG_MARKERS = listOf(
        "unavailable", "invalid", "encryption", "mandatory", "relay",
        "proxy", "tls", "engine", "initialize", "unsupported", "cannot",
        "does not support", "not supported", "fallback", "fields:",
        "registration failed (",
    )
}
