package org.evensteven.phone.data

/**
 * Resolves the line label shown for one persisted SIP call-history row.
 *
 * `sip_call_logs.account_label` is the account label captured when the call
 * was recorded: it is history, not a cache of the current account table. A
 * later rename of the SIP account must never rewrite it, so a non-blank
 * stored snapshot always wins and [currentAccountLabel] is not even
 * consulted for it. Only legacy rows written before the snapshot existed
 * (null/blank label) fall back to the account's current label, and finally
 * to [FALLBACK].
 */
object SipHistoryLineLabel {
    const val FALLBACK: String = "SIP"

    fun resolve(storedLabel: String?, currentAccountLabel: () -> String?): String {
        val snapshot = storedLabel.orEmpty()
        if (snapshot.isNotBlank()) return snapshot
        return currentAccountLabel().orEmpty().ifBlank { FALLBACK }
    }
}
