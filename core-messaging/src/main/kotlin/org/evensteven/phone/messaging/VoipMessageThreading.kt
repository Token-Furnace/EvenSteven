package org.evensteven.phone.messaging

import org.evensteven.phone.model.CallIdentity

/**
 * Pure conversation/threading policy for VoIP messages (#18).
 *
 * Extracted verbatim from `VoipMessageRepository`'s companion, which now
 * delegates here. Thread keys are account-scoped
 * (`"${accountId}|${canonicalRemoteLowercased}"`), so two accounts cannot
 * share a thread accidentally. The SQLite store stays in `:app`; this
 * object is Android-free so the policy is testable on the JVM.
 */
object VoipMessageThreading {

    fun normalizeRemoteAddress(raw: String): String {
        val noScheme = CallIdentity.stripSipScheme(raw.trim())
            .substringBefore(';')
            .trim()
        // Strip optional :port on IPv4/domain host so 100@pbx:5060 and 100@pbx share one thread
        val atIdx = noScheme.indexOf('@')
        if (atIdx > 0) {
            val user = noScheme.substring(0, atIdx)
            val hostPart = noScheme.substring(atIdx + 1)
            val hostNoPort = if (hostPart.startsWith("[")) {
                val close = hostPart.indexOf(']')
                if (close < 0) hostPart else hostPart.substring(0, close + 1)
            } else {
                hostPart.substringBefore(':')
            }
            return "$user@$hostNoPort"
        }
        return noScheme
    }

    /**
     * Canonicalizes a SIP peer address by expanding a bare extension/username with [defaultDomain]
     * so outgoing ("100") and incoming ("100@pbx.local") messages always map to the same thread.
     */
    fun canonicalizeRemoteAddress(raw: String, defaultDomain: String = ""): String {
        val base = normalizeRemoteAddress(raw)
        if (base.isEmpty() || base.contains('@')) return base
        val dom = domainWithoutPort(defaultDomain)
        return if (dom.isNotEmpty()) "$base@$dom" else base
    }

    /**
     * Port-stripped domain host, bracket-aware (#51 remainder: the old
     * first-colon split mangled bracketed IPv6 literals to "[2001"). Bracketed
     * IPv6 keeps its brackets and inner colons; everything else keeps the old
     * first-colon port strip.
     */
    fun domainWithoutPort(domain: String): String {
        val t = domain.trim()
        if (!t.startsWith("[")) return t.substringBefore(':')
        val close = t.indexOf(']')
        if (close < 0) return t.substringBefore(':')
        return t.substring(0, close + 1)
    }

    fun threadKeyOf(accountId: String, remoteAddress: String, defaultDomain: String = ""): String =
        "${accountId.trim()}|${canonicalizeRemoteAddress(remoteAddress, defaultDomain).lowercase()}"

    fun isValidSipMessageTarget(raw: String): Boolean {
        val cleaned = normalizeRemoteAddress(raw)
        if (cleaned.isEmpty()) return false
        return !cleaned.any { it.isWhitespace() }
    }
}
