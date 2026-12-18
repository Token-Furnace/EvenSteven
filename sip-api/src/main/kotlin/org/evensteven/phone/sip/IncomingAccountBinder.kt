package org.evensteven.phone.sip

/**
 * Decides which local SIP account an incoming call belongs to (issue #49).
 *
 * [Entry.username] / [Entry.domain] must already be normalized by the caller
 * exactly as the former `accountIdForIncoming` tier-1 used `SipAccount`
 * values: username = `SipAccount.cleanUser`
 * (`username.trim().substringBefore('@')`), domain = `SipAccount.domain.trim()`.
 * [resolve]'s toUser/toDomain are the raw SDK `Address.username` / `.domain`,
 * compared as the old tier-1 did: username exact (case-sensitive), domain
 * case-insensitive. No first-match fallback: anything but a single match on
 * a tier is [Result.Ambiguous] / [Result.Unresolved].
 *
 * Exception to SDK precedence (#49 steps 2-3): when the full incoming
 * identity (username+domain) matches more than one configured account,
 * the call is [Result.Ambiguous] with `candidates` = that match count,
 * before any SDK association is honored. Duplicate-identity accounts are
 * indistinguishable by address, so an SDK pick among them would depend on
 * account order; the refusal must be identical regardless of order or SDK
 * association. When the full identity matches exactly one account (or
 * none), the existing precedence is preserved: SDK association, then the
 * unique tier-1 / tier-2 address match.
 */
object IncomingAccountBinder {

    data class Entry(val accountId: String, val username: String, val domain: String)

    sealed interface Result {
        data class Exact(val accountId: String) : Result

        /** [candidates] is the number of configured accounts that matched. */
        data class Ambiguous(val candidates: Int) : Result
        data object Unresolved : Result
    }

    fun resolve(
        exactId: String?,
        toUser: String?,
        toDomain: String?,
        accounts: List<Entry>
    ): Result {
        // Tier-1 (full username+domain identity) ambiguity is decided
        // before the SDK association below: with duplicate identities the
        // SDK pick is arbitrary, so refuse identically for every order/SDK.
        val tier1 = if (!toUser.isNullOrBlank() && !toDomain.isNullOrBlank()) {
            accounts.filter {
                it.username == toUser && it.domain.equals(toDomain, ignoreCase = true)
            }
        } else {
            emptyList()
        }
        if (tier1.size > 1) return Result.Ambiguous(tier1.size)

        if (!exactId.isNullOrBlank()) {
            accounts.firstOrNull { it.accountId == exactId }?.let { return Result.Exact(it.accountId) }
        }
        if (toUser.isNullOrBlank()) return Result.Unresolved

        if (tier1.size == 1) return Result.Exact(tier1.single().accountId)

        val tier2 = accounts.filter { it.username == toUser }
        return when (tier2.size) {
            1 -> Result.Exact(tier2.single().accountId)
            0 -> Result.Unresolved
            else -> Result.Ambiguous(tier2.size)
        }
    }
}
