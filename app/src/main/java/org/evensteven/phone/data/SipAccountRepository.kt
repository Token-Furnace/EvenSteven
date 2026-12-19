package org.evensteven.phone.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.messaging.MessageRelayConfig
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.push.WebPushCrypto
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Local-only, Keystore AES-256-GCM encrypted repository for SIP accounts.
 * Intentionally has NO getDefaultAccount() fallback to enforce strict line selection.
 */
class SipAccountRepository(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _accounts = MutableStateFlow<List<SipAccount>>(emptyList())
    val accounts: StateFlow<List<SipAccount>> = _accounts.asStateFlow()

    private var records = loadAccounts()
    private var messageRelays: Map<String, MessageRelayConfig>? = null

    init {
        _accounts.value = records.accounts
    }

    fun getAccounts(): List<SipAccount> = _accounts.value

    fun getAccount(id: String): SipAccount? = _accounts.value.firstOrNull { it.id == id }

    @Synchronized
    fun saveAccount(account: SipAccount) = persistAccounts(records.save(account))

    @Synchronized
    fun deleteAccount(accountId: String) {
        persistAccounts(records.delete(accountId))
        if (accountId in getMessageRelays()) setMessageRelay(accountId, null)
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

    private fun persistAccounts(updated: SipAccountRecords) {
        if (updated === records) return
        val encrypted = encrypt(updated.encode())
        prefs.edit().putString(KEY_ACCOUNTS_ENC, encrypted).apply()
        records = updated
        _accounts.value = updated.accounts
    }

    private fun loadAccounts(): SipAccountRecords {
        val raw = prefs.getString(KEY_ACCOUNTS_ENC, null)
        val json = raw?.let(::decrypt) ?: "[]"
        return try {
            SipAccountRecords.decode(json)
        } catch (_: Exception) {
            SipAccountRecords.decode("[]")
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
        private const val PREFS_NAME = "evensteven_sip_accounts"
        private const val KEY_ACCOUNTS_ENC = "accounts_enc"
        private const val KEY_TS_AUTH_KEY_ENC = "ts_auth_key_enc"
        private const val KEY_NTFY_AUTH_TOKEN_ENC = "ntfy_auth_token_enc"
        private const val KEY_WEBPUSH_KEYS_ENC = "webpush_keys_enc"
        private const val KEY_MESSAGE_RELAYS_ENC = "message_relays_enc"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "evensteven_sip_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
