package org.evensteven.phone.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.messaging.MessageRelayConfig
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.push.WebPushCrypto
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.evensteven.phone.data.backup.PrefsCheckpoint

/**
 * Local-only, Keystore AES-256-GCM encrypted repository for SIP accounts.
 * Intentionally has NO getDefaultAccount() fallback to enforce strict line selection.
 *
 * Issue #591 store safety:
 * - One malformed row never drops the good ones: it is quarantined (raw
 *   text kept, in a separate encrypted prefs key) while the good rows
 *   load and save normally.
 * - If the store cannot be decrypted or parsed at all, [isStoreUnreadable]
 *   is set and every write is refused (returns false, blob untouched);
 *   callers surface a visible message. No fallback to an empty store
 *   that a later save could persist over the intact blob.
 * - Persists build both payloads and encrypt them fully before a single
 *   prefs commit, so an encrypt/commit failure leaves the old blob in
 *   place. All failure logs use constant tokens (issue #532 log-guard):
 *   no account ids, names, passwords or tokens are ever interpolated.
 */
class SipAccountRepository(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _accounts = MutableStateFlow<List<SipAccount>>(emptyList())
    val accounts: StateFlow<List<SipAccount>> = _accounts.asStateFlow()

    /**
     * True when an existing accounts blob could not be decrypted or
     * parsed at all (including a present-but-unreadable quarantine blob).
     * Writes refuse while this is set; the original blob stays untouched.
     * Declared before [records] because [loadAccounts] sets it during
     * initialization (a later initializer would reset it to false).
     */
    var isStoreUnreadable: Boolean = false
        private set

    private var records = loadAccounts()
    private var messageRelays: Map<String, MessageRelayConfig>? = null
    private var voipmsTokens: Map<String, String>? = null
    private var voipmsDids: Map<String, String>? = null
    private var ntfyTopicUrls: Map<String, String>? = null
    private var providerCursors: Map<String, String>? = null

    /** Raw texts of rows quarantined at load (issue #591); kept across saves. */
    val quarantinedRowTexts: List<String>
        @Synchronized get() = records.quarantinedRowTexts

    init {
        _accounts.value = records.accounts
    }

    fun getAccounts(): List<SipAccount> = _accounts.value

    fun getAccount(id: String): SipAccount? = _accounts.value.firstOrNull { it.id == id }

    /** False when the write was refused (unreadable store, encrypt or commit failure). */
    @Synchronized
    fun saveAccount(account: SipAccount): Boolean = persistAccounts(records.save(account))

    /** False when the write was refused; see [saveAccount]. */
    @Synchronized
    fun deleteAccount(accountId: String): Boolean {
        if (!persistAccounts(records.delete(accountId))) return false
        if (accountId in getMessageRelays()) setMessageRelay(accountId, null)
        if (accountId in getVoipMsTokens()) setVoipMsToken(accountId, null)
        if (accountId in getVoipMsDids()) setVoipMsDid(accountId, null)
        if (accountId in getNtfyTopicUrls()) setNtfyTopicUrl(accountId, null)
        if (getProviderCursor(accountId).isNotEmpty()) setProviderCursor(accountId, "")
        return true
    }

    fun getTailscaleAuthKey(): String {
        val raw = prefs.getString(KEY_TS_AUTH_KEY_ENC, null) ?: return ""
        return decrypt(raw).orEmpty()
    }

    fun setTailscaleAuthKey(authKey: String) {
        val trimmed = authKey.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(KEY_TS_AUTH_KEY_ENC).apply()
        } else {
            prefs.edit().putString(KEY_TS_AUTH_KEY_ENC, encrypt(trimmed)).apply()
        }
    }

    fun getNtfyAuthToken(): String {
        val raw = prefs.getString(KEY_NTFY_AUTH_TOKEN_ENC, null) ?: return ""
        return decrypt(raw).orEmpty()
    }

    fun setNtfyAuthToken(token: String) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(KEY_NTFY_AUTH_TOKEN_ENC).apply()
        } else {
            prefs.edit().putString(KEY_NTFY_AUTH_TOKEN_ENC, encrypt(trimmed)).apply()
        }
    }

    /**
     * Message relays by account id (issue #42), encrypted like the tokens
     * above. A relay token opens one number's messages; provider logins are
     * never stored here.
     */
    @Synchronized
    fun getMessageRelays(): Map<String, MessageRelayConfig> = messageRelays ?: run {
        val json = prefs.getString(KEY_MESSAGE_RELAYS_ENC, null)?.let(::decrypt)
        val all = runCatching { JSONObject(json ?: "{}") }.getOrDefault(JSONObject())
        all.keys().asSequence().associateWith { id ->
            all.getJSONObject(id).let { MessageRelayConfig(it.getString("url"), it.getString("token"), it.optString("cert")) }
        }.also { messageRelays = it }
    }

    /** Null removes the relay of [accountId]. */
    @Synchronized
    fun setMessageRelay(accountId: String, relay: MessageRelayConfig?) {
        val updated = if (relay == null) getMessageRelays() - accountId else getMessageRelays() + (accountId to relay)
        val json = JSONObject()
        updated.forEach { (id, r) -> json.put(id, JSONObject().put("url", r.url).put("token", r.token).put("cert", r.certSha256)) }
        prefs.edit().putString(KEY_MESSAGE_RELAYS_ENC, encrypt(json.toString())).apply()
        messageRelays = updated
    }

    /**
     * voip.ms 3CX direct sending tokens by account id, encrypted like the
     * relay tokens above. One token opens exactly one line's sending address.
     */
    @Synchronized
    fun getVoipMsTokens(): Map<String, String> = voipmsTokens ?: run {
        val json = prefs.getString(KEY_VOIPMS_3CX_TOKENS_ENC, null)?.let(::decrypt)
        val all = runCatching { JSONObject(json ?: "{}") }.getOrDefault(JSONObject())
        all.keys().asSequence().associateWith { id -> all.getString(id) }
            .also { voipmsTokens = it }
    }

    /** Null removes the token of [accountId]. */
    @Synchronized
    fun setVoipMsToken(accountId: String, token: String?) {
        val updated = if (token == null) getVoipMsTokens() - accountId else getVoipMsTokens() + (accountId to token)
        val json = JSONObject()
        updated.forEach { (id, t) -> json.put(id, t) }
        prefs.edit().putString(KEY_VOIPMS_3CX_TOKENS_ENC, encrypt(json.toString())).apply()
        voipmsTokens = updated
    }

    /**
     * Settings backup (issue #783). Lines always; with [includeCredentials] also every
     * secret (line passwords, proxy and TURN passwords, Tailscale auth key, ntfy token,
     * relay and voip.ms tokens). Without it all secret fields are blanked.
     */
    @Synchronized
    fun exportSnapshot(includeCredentials: Boolean): JSONObject {
        val rows = JSONArray(records.encode())
        val out = JSONObject()
        if (!includeCredentials) {
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                SECRET_ROW_FIELDS.forEach { if (row.has(it)) row.put(it, "") }
            }
        }
        out.put("sipAccounts", rows)
        val dids = JSONObject()
        getVoipMsDids().forEach { (id, d) -> dids.put(id, d) }
        out.put("voipmsDids", dids)
        if (includeCredentials) {
            val relays = JSONObject()
            getMessageRelays().forEach { (id, r) ->
                relays.put(id, JSONObject().put("url", r.url).put("token", r.token).put("cert", r.certSha256))
            }
            val tokens = JSONObject()
            getVoipMsTokens().forEach { (id, t) -> tokens.put(id, t) }
            out.put(
                "credentials",
                JSONObject()
                    .put("tailscaleAuthKey", getTailscaleAuthKey())
                    .put("ntfyAuthToken", getNtfyAuthToken())
                    .put("messageRelays", relays)
                    .put("voipmsTokens", tokens)
            )
        }
        return out
    }

    /** True when every line of [snapshot] can be read; used to validate before any write. */
    fun canRestoreSnapshot(snapshot: JSONObject): Boolean = runCatching {
        SipAccountRecords.decode(snapshot.getJSONArray("sipAccounts").toString()).quarantinedRowTexts.isEmpty()
    }.getOrDefault(false)

    /**
     * A file without credentials is not authenticated, so a stored secret stays only with the
     * server and user it was entered for: an edited file must not send it somewhere else.
     */
    private fun keepSecrets(row: JSONObject, existing: SipAccount) {
        val restored = SipAccountRecords.decode(JSONArray().put(row).toString()).accounts.singleOrNull() ?: return
        fun keep(field: String, secret: String, target: (SipAccount) -> List<Any?>) {
            if (row.optString(field).isEmpty() && target(restored) == target(existing)) row.put(field, secret)
        }
        keep("password", existing.password) {
            listOf(it.username, it.authUsername, it.domain, it.port, it.outboundProxy, it.transport,
                it.signalingProxyType, it.signalingProxyHost, it.signalingProxyPort, it.signalingProxyTls)
        }
        keep("signalingProxyPassword", existing.signalingProxyPassword) {
            listOf(it.signalingProxyType, it.signalingProxyHost, it.signalingProxyPort, it.signalingProxyUsername, it.signalingProxyTls)
        }
        keep("turnRelayPassword", existing.turnRelayPassword) {
            listOf(it.turnRelayHost, it.turnRelayPort, it.turnRelayUsername, it.turnRelayTransport)
        }
    }

    /** Captures lines and credentials as stored; the returned action puts them back after a failed restore. */
    @Synchronized
    fun checkpoint(): () -> Unit {
        val stored = PrefsCheckpoint(prefs)
        val before = records
        return { rollbackTo(stored, before) }
    }

    @Synchronized
    private fun rollbackTo(stored: PrefsCheckpoint, before: SipAccountRecords) {
        stored.rollback()
        records = before
        _accounts.value = before.accounts
        // Read again from the store on next use.
        messageRelays = null
        voipmsTokens = null
        voipmsDids = null
    }

    /**
     * Replaces lines and (when present in [snapshot]) credentials, re-encrypting under THIS
     * install's Keystore key. Everything is parsed and validated before the first write.
     * When the snapshot has no credentials, existing secrets of lines with the same id and
     * the same server are kept. Returns false if the data is unusable, the store refuses writes or a write fails; the
     * caller then undoes it with [checkpoint].
     */
    @Synchronized
    fun restoreSnapshot(snapshot: JSONObject): Boolean {
        if (isStoreUnreadable) return false
        val rows = snapshot.optJSONArray("sipAccounts") ?: return false
        val cred = snapshot.optJSONObject("credentials")
        if (cred == null) {
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val existing = records.accounts.firstOrNull { it.id == row.optString("id") } ?: continue
                keepSecrets(row, existing)
            }
        }
        val decoded = try {
            SipAccountRecords.decode(rows.toString())
        } catch (_: Exception) {
            return false
        }
        if (decoded.quarantinedRowTexts.isNotEmpty()) return false
        val relays: Map<String, MessageRelayConfig>?
        val tokens: Map<String, String>?
        val dids: Map<String, String>?
        try {
            relays = cred?.getJSONObject("messageRelays")?.let { all ->
                all.keys().asSequence().associateWith { id ->
                    all.getJSONObject(id).let { MessageRelayConfig(it.getString("url"), it.getString("token"), it.optString("cert")) }
                }
            }
            tokens = cred?.getJSONObject("voipmsTokens")?.let { all ->
                all.keys().asSequence().associateWith { id -> all.getString(id) }
            }
            // Absent in backups made before this field existed: leave the stored numbers alone.
            dids = snapshot.optJSONObject("voipmsDids")?.let { all ->
                all.keys().asSequence().associateWith { id -> all.getString(id) }
            }
        } catch (_: Exception) {
            return false
        }
        // Encrypt everything first: a Keystore failure must come before any write.
        val extras = prefs.edit()
        try {
            dids?.let { extras.putString(KEY_VOIPMS_3CX_DIDS_ENC, encrypt(JSONObject(it).toString())) }
            if (cred != null) {
                fun putSecret(key: String, value: String) {
                    val trimmed = value.trim()
                    if (trimmed.isEmpty()) extras.remove(key) else extras.putString(key, encrypt(trimmed))
                }
                putSecret(KEY_TS_AUTH_KEY_ENC, cred.optString("tailscaleAuthKey"))
                putSecret(KEY_NTFY_AUTH_TOKEN_ENC, cred.optString("ntfyAuthToken"))
                extras.putString(KEY_MESSAGE_RELAYS_ENC, encrypt(JSONObject().also { j ->
                    relays?.forEach { (id, r) -> j.put(id, JSONObject().put("url", r.url).put("token", r.token).put("cert", r.certSha256)) }
                }.toString()))
                extras.putString(KEY_VOIPMS_3CX_TOKENS_ENC, encrypt(JSONObject(tokens.orEmpty()).toString()))
            }
        } catch (_: Exception) {
            Log.w(TAG, "sip_backup_restore_encrypt_failed")
            return false
        }
        if (!persistAccounts(decoded.withQuarantinedRowTexts(records.quarantinedRowTexts))) return false
        if (!extras.commit()) return false
        if (dids != null) voipmsDids = dids
        if (cred != null) {
            messageRelays = relays ?: emptyMap()
            voipmsTokens = tokens ?: emptyMap()
        }
        return true
    }

    /**
     * The line's voip.ms 3CX sending DID by account id, encrypted like the
     * tokens above: the ten-digit North American number this line sends
     * from. Empty when unset.
     */
    @Synchronized
    fun getVoipMsDids(): Map<String, String> = voipmsDids ?: run {
        val json = prefs.getString(KEY_VOIPMS_3CX_DIDS_ENC, null)?.let(::decrypt)
        val all = runCatching { JSONObject(json ?: "{}") }.getOrDefault(JSONObject())
        all.keys().asSequence().associateWith { id -> all.getString(id) }
            .also { voipmsDids = it }
    }

    /** The line's sending DID, ten digits without formatting, or empty when unset. */
    fun getVoipMsDid(accountId: String): String = getVoipMsDids()[accountId].orEmpty()

    /** Null removes the DID of [accountId]. */
    @Synchronized
    fun setVoipMsDid(accountId: String, did: String?) {
        val updated = if (did == null) getVoipMsDids() - accountId else getVoipMsDids() + (accountId to did)
        val json = JSONObject()
        updated.forEach { (id, d) -> json.put(id, d) }
        prefs.edit().putString(KEY_VOIPMS_3CX_DIDS_ENC, encrypt(json.toString())).apply()
        voipmsDids = updated
    }

    /**
     * ntfy topic URLs by account id for the voip.ms webhook mailbox,
     * encrypted like the relay and voip.ms tokens above: a topic is a
     * secret anyone could post to. One malformed row is skipped, the
     * good rows still load. Null/absent per line = mailbox off.
     */
    @Synchronized
    fun getNtfyTopicUrls(): Map<String, String> = ntfyTopicUrls ?: run {
        val json = prefs.getString(KEY_NTFY_TOPIC_URLS_ENC, null)?.let(::decrypt)
        decodeStringMap(json).also { ntfyTopicUrls = it }
    }

    @Synchronized
    fun getNtfyTopicUrl(accountId: String): String? = getNtfyTopicUrls()[accountId]

    /** Null removes the topic URL of [accountId]. False when the write was refused. */
    @Synchronized
    fun setNtfyTopicUrl(accountId: String, url: String?): Boolean {
        if (isStoreUnreadable) {
            Log.w(TAG, "ntfy_topic_save_refused_unreadable_store")
            return false
        }
        val clean = url?.trim()?.takeIf { it.isNotEmpty() }
        val updated = if (clean == null) getNtfyTopicUrls() - accountId else getNtfyTopicUrls() + (accountId to clean)
        val encrypted = try {
            val json = JSONObject()
            updated.forEach { (id, u) -> json.put(id, u) }
            encrypt(json.toString())
        } catch (_: Exception) {
            Log.w(TAG, "ntfy_topic_save_encrypt_failed")
            return false
        }
        prefs.edit().putString(KEY_NTFY_TOPIC_URLS_ENC, encrypted).apply()
        ntfyTopicUrls = updated
        return true
    }

    /**
     * Last mailbox cursor per account id, for `since=` on the next fetch
     * after a restart, stored like the topics above. Empty = never
     * fetched for this topic yet: the mailbox port reads that as
     * `since=all`, which is the first-enable start (see FINDINGS).
     * [setProviderCursor] with "" clears the line's cursor.
     */
    @Synchronized
    fun getProviderCursor(accountId: String): String = getProviderCursors()[accountId].orEmpty()

    /** False when the write was refused. */
    @Synchronized
    fun setProviderCursor(accountId: String, cursor: String): Boolean {
        if (isStoreUnreadable) {
            Log.w(TAG, "provider_cursor_save_refused_unreadable_store")
            return false
        }
        val updated = if (cursor.isEmpty()) getProviderCursors() - accountId else getProviderCursors() + (accountId to cursor)
        val encrypted = try {
            val json = JSONObject()
            updated.forEach { (id, c) -> json.put(id, c) }
            encrypt(json.toString())
        } catch (_: Exception) {
            Log.w(TAG, "provider_cursor_save_encrypt_failed")
            return false
        }
        prefs.edit().putString(KEY_PROVIDER_CURSOR_ENC, encrypted).apply()
        providerCursors = updated
        return true
    }

    @Synchronized
    private fun getProviderCursors(): Map<String, String> = providerCursors ?: run {
        val json = prefs.getString(KEY_PROVIDER_CURSOR_ENC, null)?.let(::decrypt)
        decodeStringMap(json).also { providerCursors = it }
    }

    /** String-valued rows only; one malformed row never drops the good ones. */
    private fun decodeStringMap(json: String?): Map<String, String> {
        val all = runCatching { JSONObject(json ?: "{}") }.getOrDefault(JSONObject())
        val map = mutableMapOf<String, String>()
        val keys = all.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val value = all.opt(id) as? String
            if (!value.isNullOrBlank()) map[id] = value
        }
        return map
    }

    /** This device's encrypted Web Push (RFC 8291) keys, made on first use; kept encrypted like the tokens. */
    fun getOrCreateWebPushKeys(): WebPushCrypto.Keys {
        prefs.getString(KEY_WEBPUSH_KEYS_ENC, null)?.let(::decrypt)?.split('.')?.takeIf { it.size == 3 }?.let { p ->
            return WebPushCrypto.Keys(WebPushCrypto.unb64(p[0]), WebPushCrypto.unb64(p[1]), WebPushCrypto.unb64(p[2]))
        }
        val keys = WebPushCrypto.generateKeys()
        val packed = listOf(keys.privateKeyPkcs8, keys.publicKey, keys.authSecret).joinToString(".") { WebPushCrypto.b64(it) }
        prefs.edit().putString(KEY_WEBPUSH_KEYS_ENC, encrypt(packed)).apply()
        return keys
    }

    /**
     * Builds the full payload (good rows + quarantined raw texts) and
     * encrypts it before touching prefs, then writes both keys in one
     * commit. Any failure refuses the write and leaves the stored blob
     * exactly as it was. Returns false on refusal.
     */
    private fun persistAccounts(updated: SipAccountRecords): Boolean {
        if (updated === records) return true
        if (isStoreUnreadable) {
            Log.w(TAG, "sip_account_save_refused_unreadable_store")
            return false
        }
        val encryptedAccounts = try {
            encrypt(updated.encode())
        } catch (_: Exception) {
            Log.w(TAG, "sip_account_persist_encrypt_failed")
            return false
        }
        val encryptedQuarantine = if (updated.quarantinedRowTexts.isEmpty()) {
            null
        } else {
            try {
                encrypt(JSONArray(updated.quarantinedRowTexts).toString())
            } catch (_: Exception) {
                Log.w(TAG, "sip_account_persist_encrypt_failed")
                return false
            }
        }
        val editor = prefs.edit().putString(KEY_ACCOUNTS_ENC, encryptedAccounts)
        if (encryptedQuarantine == null) {
            editor.remove(KEY_ACCOUNTS_QUARANTINE_ENC)
        } else {
            editor.putString(KEY_ACCOUNTS_QUARANTINE_ENC, encryptedQuarantine)
        }
        if (!editor.commit()) {
            Log.w(TAG, "sip_account_persist_commit_failed")
            return false
        }
        records = updated
        _accounts.value = updated.accounts
        return true
    }

    private fun loadAccounts(): SipAccountRecords {
        val raw = prefs.getString(KEY_ACCOUNTS_ENC, null) ?: return emptyWithStoredQuarantine()
        val json = decrypt(raw)
        if (json == null) {
            // Decrypt failure (incl. Keystore alias loss): the blob may
            // still be recoverable, so refuse writes instead of treating
            // the store as empty (issue #591).
            isStoreUnreadable = true
            Log.w(TAG, "sip_account_store_unreadable_decrypt")
            return SipAccountRecords.decode("[]")
        }
        val decoded = try {
            SipAccountRecords.decode(json)
        } catch (_: Exception) {
            isStoreUnreadable = true
            Log.w(TAG, "sip_account_store_unreadable_parse")
            return SipAccountRecords.decode("[]")
        }
        val storedQuarantine = loadStoredQuarantine()
        if (storedQuarantine == null) {
            // A present quarantine blob that cannot be read means a
            // later save could not be trusted to preserve it.
            isStoreUnreadable = true
            Log.w(TAG, "sip_account_quarantine_unreadable")
            return decoded
        }
        val merged = (storedQuarantine + decoded.quarantinedRowTexts).distinct()
        if (decoded.quarantinedRowTexts.isNotEmpty()) {
            Log.w(TAG, "sip_account_rows_quarantined")
        }
        return decoded.withQuarantinedRowTexts(merged)
    }

    /** No accounts blob: a fresh/empty store is healthy and writable. */
    private fun emptyWithStoredQuarantine(): SipAccountRecords {
        val stored = loadStoredQuarantine()
        if (stored == null) {
            isStoreUnreadable = true
            Log.w(TAG, "sip_account_quarantine_unreadable")
            return SipAccountRecords.decode("[]")
        }
        return SipAccountRecords.decode("[]").withQuarantinedRowTexts(stored)
    }

    /**
     * The persisted quarantined raw texts, or null when a quarantine
     * blob exists but cannot be decrypted or parsed. An absent key is
     * an empty list (healthy).
     */
    private fun loadStoredQuarantine(): List<String>? {
        val raw = prefs.getString(KEY_ACCOUNTS_QUARANTINE_ENC, null) ?: return emptyList()
        val json = decrypt(raw) ?: return null
        return try {
            val array = JSONArray(json)
            List(array.length()) { array.getString(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        ks.getKey(KEY_ALIAS, null)?.let { return it as SecretKey }

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encrypt(plainText: String): String {
        return try {
            encryptWithKey(plainText, getOrCreateKey())
        } catch (_: Exception) {
            // Recover once if OEM KeyStore invalidated the existing alias
            runCatching {
                val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                ks.deleteEntry(KEY_ALIAS)
            }
            encryptWithKey(plainText, getOrCreateKey())
        }
    }

    private fun encryptWithKey(plainText: String, key: SecretKey): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(1 + iv.size + cipherBytes.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(cipherBytes, 0, combined, 1 + iv.size, cipherBytes.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String? {
        return try {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size < 2) return null
            val ivLen = combined[0].toInt() and 0xFF
            if (1 + ivLen >= combined.size) return null
            val iv = combined.copyOfRange(1, 1 + ivLen)
            val cipherBytes = combined.copyOfRange(1 + ivLen, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private val SECRET_ROW_FIELDS = listOf("password", "signalingProxyPassword", "turnRelayPassword")
        private const val TAG = "EvenStevenSipAccounts"
        private const val PREFS_NAME = "evensteven_sip_accounts"
        private const val KEY_ACCOUNTS_ENC = "accounts_enc"
        private const val KEY_ACCOUNTS_QUARANTINE_ENC = "accounts_quarantine_enc"
        private const val KEY_TS_AUTH_KEY_ENC = "ts_auth_key_enc"
        private const val KEY_NTFY_AUTH_TOKEN_ENC = "ntfy_auth_token_enc"
        private const val KEY_WEBPUSH_KEYS_ENC = "webpush_keys_enc"
        private const val KEY_MESSAGE_RELAYS_ENC = "message_relays_enc"
        private const val KEY_VOIPMS_3CX_TOKENS_ENC = "voipms_3cx_tokens_enc"
        private const val KEY_VOIPMS_3CX_DIDS_ENC = "voipms_3cx_dids_enc"
        private const val KEY_NTFY_TOPIC_URLS_ENC = "ntfy_topic_urls_enc"
        private const val KEY_PROVIDER_CURSOR_ENC = "provider_cursor_enc"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "evensteven_sip_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
