package org.evensteven.phone.eventlog.accounts

import org.evensteven.phone.model.SipAccount
import java.security.MessageDigest

/** Everything read from the pre-#851 store, handed to [SipAccountsStore.importOnce]. */
data class LegacyAccounts(
    val accounts: List<SipAccount>,
    val relays: Map<String, MessageRelayRecord>,
    val voipMsTokens: Map<String, String>,
    val voipMsDids: Map<String, String>,
    /** ts_auth_key, ntfy_auth_token, webpush_keys: the store's own value names. */
    val values: Map<String, String>,
    /** Rows the old reader could not map; their text stays in the old file only. */
    val unreadableRows: Int,
)

/**
 * A line under policy review is not saved by [SipAccountsStore.saveAccount] and
 * [toRow] drops the flag, so an import stores an unknown transport: [toAccount]
 * then keeps the line disabled for review, never silently cleartext.
 */
internal fun SipAccount.toImportRow(): SipAccountRow =
    if (requiresPolicyReview) toRow().copy(transport = "REVIEW", enabled = false) else toRow()

/** One line of the list of imported items; kept inside the encrypted database only. */
internal fun importItemHash(kind: String, id: String, content: String): String =
    MessageDigest.getInstance("SHA-256").digest("$kind\u0000$id\u0000$content".toByteArray())
        .joinToString("") { "%02x".format(it) }
