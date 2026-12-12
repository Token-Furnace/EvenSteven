package org.novadialer.phone.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.novadialer.phone.model.ProviderPreset
import org.novadialer.phone.model.SipAccount
import org.novadialer.phone.model.SipMediaEncryption
import org.novadialer.phone.model.SipTransport
import org.novadialer.phone.push.WebPushCrypto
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

    init {
        _accounts.value = loadAccounts()
    }

    fun getAccounts(): List<SipAccount> = _accounts.value

    fun getAccount(id: String): SipAccount? = _accounts.value.firstOrNull { it.id == id }

    fun saveAccount(account: SipAccount) {
        val current = _accounts.value.toMutableList()
        val idx = current.indexOfFirst { it.id == account.id }
        if (idx >= 0) {
            current[idx] = account
        } else {
            current.add(account)
        }
        persistAccounts(current)
        _accounts.value = current
    }

    fun deleteAccount(accountId: String) {
        val updated = _accounts.value.filterNot { it.id == accountId }
        persistAccounts(updated)
        _accounts.value = updated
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

    private fun persistAccounts(list: List<SipAccount>) {
        val array = JSONArray()
        list.forEach { acc ->
            array.put(
                JSONObject().apply {
                    put("id", acc.id)
                    put("displayName", acc.displayName)
                    put("username", acc.username)
                    put("authUsername", acc.authUsername)
                    put("password", acc.password)
                    put("domain", acc.domain)
                    put("port", acc.port)
                    put("outboundProxy", acc.outboundProxy)
                    put("transport", acc.transport.name)
                    put("preset", acc.preset.name)
                    put("enabled", acc.enabled)
                    put("useEmbeddedTailscale", acc.useEmbeddedTailscale)
                    put("mediaEncryption", acc.mediaEncryption.name)
                    put("mediaEncryptionMandatory", acc.mediaEncryptionMandatory)
                    put("registerExpirySec", acc.registerExpirySec)
                    put("keepAliveIntervalSec", acc.keepAliveIntervalSec)
                }
            )
        }
        val encrypted = encrypt(array.toString())
        prefs.edit().putString(KEY_ACCOUNTS_ENC, encrypted).apply()
    }

    private fun loadAccounts(): List<SipAccount> {
        val raw = prefs.getString(KEY_ACCOUNTS_ENC, null) ?: return emptyList()
        val json = decrypt(raw) ?: return emptyList()
        return try {
            val array = JSONArray(json)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    add(
                        SipAccount(
                            id = obj.getString("id"),
                            displayName = obj.optString("displayName", ""),
                            username = obj.getString("username"),
                            authUsername = obj.optString("authUsername", ""),
                            password = obj.getString("password"),
                            domain = obj.getString("domain"),
                            port = obj.optInt("port", 5060),
                            outboundProxy = obj.optString("outboundProxy", ""),
                            transport = runCatching {
                                SipTransport.valueOf(obj.optString("transport", "UDP"))
                            }.getOrDefault(SipTransport.UDP),
                            preset = runCatching {
                                ProviderPreset.valueOf(obj.optString("preset", "CUSTOM"))
                            }.getOrDefault(ProviderPreset.CUSTOM),
                            enabled = obj.optBoolean("enabled", true),
                            useEmbeddedTailscale = obj.optBoolean("useEmbeddedTailscale", false),
                            mediaEncryption = runCatching {
                                SipMediaEncryption.valueOf(obj.optString("mediaEncryption", "NONE"))
                            }.getOrDefault(SipMediaEncryption.NONE),
                            mediaEncryptionMandatory = obj.optBoolean("mediaEncryptionMandatory", false),
                            registerExpirySec = obj.optInt("registerExpirySec", 180),
                            keepAliveIntervalSec = obj.optInt("keepAliveIntervalSec", 25)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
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
        private const val PREFS_NAME = "novadialer_sip_accounts"
        private const val KEY_ACCOUNTS_ENC = "accounts_enc"
        private const val KEY_TS_AUTH_KEY_ENC = "ts_auth_key_enc"
        private const val KEY_NTFY_AUTH_TOKEN_ENC = "ntfy_auth_token_enc"
        private const val KEY_WEBPUSH_KEYS_ENC = "webpush_keys_enc"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "novadialer_sip_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
