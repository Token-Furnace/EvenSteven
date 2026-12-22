package org.evensteven.phone.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.eventlog.accounts.MessageRelayRecord
import org.evensteven.phone.eventlog.accounts.SipAccountsStore
import org.evensteven.phone.messaging.MessageRelayConfig
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.push.WebPushCrypto

/**
 * Local-only SIP-accounts repository (#851 step 3, store C).
 *
 * The storage moved from a Keystore-encrypted SharedPreferences blob to the
 * app's encrypted foundation: [SipAccountsStore] (Room + SQLCipher, separate
 * database file and separate AndroidKeyStore alias). This class keeps the
 * synchronous public API the engine sync, settings editors and push adapters
 * already use, and adds no second storage.
 *
 * An update imports the old encrypted preferences once
 * ([LegacySipAccountImport]); the old file and alias are never changed.
 *
 * Store safety (issue #591, preserved): one bad row never drops the good ones;
 * if the store cannot be decrypted at all, [isStoreUnreadable] is set and every
 * write is refused - no fallback to an empty store that a later save could
 * persist over intact data. All failure logs use constant tokens: no account
 * ids, names, passwords or tokens are ever interpolated.
 */
class SipAccountRepository(context: Context) {

    private val store = SipAccountsStore.open(context).also { store ->
        val app = context.applicationContext
        store.importOnce(LegacySipAccountImport.fingerprint(app)) { LegacySipAccountImport.read(app) }
    }
    private val _accounts = MutableStateFlow(store.getAccounts())
    val accounts: StateFlow<List<SipAccount>> = _accounts.asStateFlow()

    /** Packed Web Push keys held in memory only when persistence was refused. */
    private var ephemeralWebPushKeys: WebPushCrypto.Keys? = null

    /**
     * True while the encrypted store is quarantined (key lost or unreadable).
     * Writes refuse; set-aside files are kept; only an explicit reset clears it.
     */
    val isStoreUnreadable: Boolean get() = store.isQuarantined

    /** Value-free descriptions of quarantined lines; kept across saves. */
    val quarantinedRowTexts: List<String>
        @Synchronized get() = store.quarantinedRowTexts

    fun getAccounts(): List<SipAccount> = _accounts.value

    fun getAccount(id: String): SipAccount? = _accounts.value.firstOrNull { it.id == id }

    /** False when the write was refused (unreadable store or failed transaction). */
    @Synchronized
    fun saveAccount(account: SipAccount): Boolean {
        val saved = store.saveAccount(account)
        if (saved) refresh()
        return saved
    }

    /** False when the write was refused; the line and its aux rows are one transaction. */
    @Synchronized
    fun deleteAccount(accountId: String): Boolean {
        val deleted = store.deleteAccount(accountId)
        if (deleted) refresh()
        return deleted
    }

    /**
     * Explicit destructive reset of a quarantined store (future "re-enter
     * lines" settings action): drops the old key material and set-aside
     * files and starts empty. Never called automatically.
     */
    @Synchronized
    fun resetQuarantined(): Boolean {
        val reset = store.resetQuarantined()
        if (reset) refresh()
        return reset
    }

    // ---- account-adjacent secrets (moved with the accounts store) ------

    fun getTailscaleAuthKey(): String = store.getValue(KEY_TS_AUTH_KEY).orEmpty()

    fun setTailscaleAuthKey(authKey: String) {
        val trimmed = authKey.trim()
        store.setValue(KEY_TS_AUTH_KEY, trimmed.ifEmpty { null })
    }

    fun getNtfyAuthToken(): String = store.getValue(KEY_NTFY_AUTH_TOKEN).orEmpty()

    fun setNtfyAuthToken(token: String) {
        val trimmed = token.trim()
        store.setValue(KEY_NTFY_AUTH_TOKEN, trimmed.ifEmpty { null })
    }

    /** Message relays by account id (issue #42); a relay token opens one number's messages. */
    @Synchronized
    fun getMessageRelays(): Map<String, MessageRelayConfig> =
        store.getMessageRelays().mapValues {
            MessageRelayConfig(it.value.url, it.value.token, it.value.certSha256)
        }

    /** Null removes the relay of [accountId]. */
    @Synchronized
    fun setMessageRelay(accountId: String, relay: MessageRelayConfig?) {
        store.setMessageRelay(
            accountId,
            relay?.let { MessageRelayRecord(it.url, it.token, it.certSha256) },
        )
    }

    /** voip.ms 3CX direct sending tokens by account id. */
    @Synchronized
    fun getVoipMsTokens(): Map<String, String> = store.getVoipMsTokens()

    /** Null removes the token of [accountId]. */
    @Synchronized
    fun setVoipMsToken(accountId: String, token: String?) {
        store.setVoipMsToken(accountId, token)
    }

    /** The line's voip.ms 3CX sending DID by account id; empty when unset. */
    @Synchronized
    fun getVoipMsDids(): Map<String, String> = store.getVoipMsDids()

    /** The line's sending DID, ten digits without formatting, or empty when unset. */
    fun getVoipMsDid(accountId: String): String = getVoipMsDids()[accountId].orEmpty()

    /** Null removes the DID of [accountId]. */
    @Synchronized
    fun setVoipMsDid(accountId: String, did: String?) {
        store.setVoipMsDid(accountId, did)
    }

    // ---- Web Push (RFC 8291) device keys --------------------------------

    /**
     * This device's Web Push keys, made on first use and kept encrypted at
     * rest. While the store is quarantined the keys are kept in memory for
     * this process only (constant-token log) instead of silently replacing
     * persisted key material; they are persisted on the first call after an
     * explicit reset.
     */
    @Synchronized
    fun getOrCreateWebPushKeys(): WebPushCrypto.Keys {
        decodeWebPushKeys(store.getValue(KEY_WEBPUSH))?.let { return it }
        ephemeralWebPushKeys?.let { keys ->
            // Retry persistence after a quarantine reset; keep the same
            // in-memory keys while writes are still refused.
            if (store.setValue(KEY_WEBPUSH, encodeWebPushKeys(keys))) ephemeralWebPushKeys = null
            return keys
        }
        val keys = WebPushCrypto.generateKeys()
        if (!store.setValue(KEY_WEBPUSH, encodeWebPushKeys(keys))) {
            Log.w(TAG, "webpush_keys_not_persisted")
            ephemeralWebPushKeys = keys
        }
        return keys
    }

    private fun decodeWebPushKeys(packed: String?): WebPushCrypto.Keys? {
        val parts = packed?.split('.')?.takeIf { it.size == 3 } ?: return null
        return WebPushCrypto.Keys(
            WebPushCrypto.unb64(parts[0]),
            WebPushCrypto.unb64(parts[1]),
            WebPushCrypto.unb64(parts[2]),
        )
    }

    private fun encodeWebPushKeys(keys: WebPushCrypto.Keys): String =
        listOf(keys.privateKeyPkcs8, keys.publicKey, keys.authSecret)
            .joinToString(".") { WebPushCrypto.b64(it) }

    private fun refresh() {
        _accounts.value = store.getAccounts()
    }

    companion object {
        private const val TAG = "EvenStevenSipAccounts"

        // Logical names inside the encrypted store; never credentials.
        private const val KEY_TS_AUTH_KEY = "ts_auth_key"
        private const val KEY_NTFY_AUTH_TOKEN = "ntfy_auth_token"
        private const val KEY_WEBPUSH = "webpush_keys"
    }
}
