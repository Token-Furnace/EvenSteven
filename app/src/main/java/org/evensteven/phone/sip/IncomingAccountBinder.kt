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
 */
object IncomingAccountBinder {

    data class Entry(val accountId: String, val username: String, val domain: String)

    sealed interface Result {
        data class Exact(val accountId: String) : Result
        data object Ambiguous : Result
        data object Unresolved : Result
    }

    fun resolve(
        exactId: String?,
        toUser: String?,
        toDomain: String?,
        accounts: List<Entry>
    ): Result {
        if (!exactId.isNullOrBlank()) {
            accounts.firstOrNull { it.accountId == exactId }?.let { return Result.Exact(it.accountId) }
        }
        if (toUser.isNullOrBlank()) return Result.Unresolved

        if (!toDomain.isNullOrBlank()) {
            val tier1 = accounts.filter {
                it.username == toUser && it.domain.equals(toDomain, ignoreCase = true)
            }
            if (tier1.size == 1) return Result.Exact(tier1.single().accountId)
            if (tier1.size > 1) return Result.Ambiguous
        }

        val tier2 = accounts.filter { it.username == toUser }
        return when (tier2.size) {
            1 -> Result.Exact(tier2.single().accountId)
            0 -> Result.Unresolved
            else -> Result.Ambiguous
        }
    }
}
