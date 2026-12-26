package org.evensteven.phone.data

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted storage for the PhoneBlock API key (issue #1365).
 *
 * The key is stored only as an Android Keystore-encrypted blob in a dedicated
 * preferences file. It is never stored in [SettingsRepository], never in plain
 * SharedPreferences, never in [SipAccountsStore], and never exported by backup.
 *
 * Pattern follows the app's secret-storage approach (AndroidKeyStore AES-256-GCM,
 * dedicated alias, wrapped/encrypted blob in a dedicated prefs file) but uses a
 * separate alias so PhoneBlock key loss/rotation does not affect SIP account secrets.
 */
class PhoneBlockKeyStore(
    private val blobStore: BlobStore,
    private val cipher: SecretCipher = KeystoreSecretCipher(),
) {

    /** Minimal storage seam: holds only the encrypted blob, never the plaintext key. */
    interface BlobStore {
        fun read(): String?
        fun write(value: String?): Boolean
    }

    /** Encrypt/decrypt seam. Production uses Android Keystore; tests may use a JVM cipher. */
    interface SecretCipher {
        fun encrypt(plain: ByteArray): ByteArray
        fun decrypt(blob: ByteArray): ByteArray?
    }

    constructor(context: Context) : this(
        blobStore = PrefsBlobStore(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        ),
        cipher = KeystoreSecretCipher(),
    )

    /** Returns the stored API key, or null when absent/unreadable. Never logs the key. */
    fun read(): String? {
        val blob = blobStore.read() ?: return null
        val bytes = try {
            Base64.getDecoder().decode(blob)
        } catch (_: IllegalArgumentException) {
            logWarn("phoneblock_key_read_failed")
            return null
        }
        val plain = try {
            cipher.decrypt(bytes)
        } catch (_: Exception) {
            logWarn("phoneblock_key_read_failed")
            return null
        } ?: return null
        return try {
            String(plain, Charsets.UTF_8)
        } finally {
            plain.fill(0)
        }
    }

    /** Encrypts and stores [apiKey]. Returns false when the write fails. Never logs the key. */
    fun write(apiKey: String): Boolean {
        val plain = apiKey.toByteArray(Charsets.UTF_8)
        return try {
            val encrypted = cipher.encrypt(plain)
            val blob = Base64.getEncoder().withoutPadding().encodeToString(encrypted)
            blobStore.write(blob)
        } catch (_: Exception) {
            logWarn("phoneblock_key_write_failed")
            false
        } finally {
            plain.fill(0)
        }
    }

    /** Removes the stored key. Returns false when the write fails. */
    fun clear(): Boolean = try {
        blobStore.write(null)
    } catch (_: Exception) {
        logWarn("phoneblock_key_clear_failed")
        false
    }

    fun hasKey(): Boolean = blobStore.read() != null

    private class PrefsBlobStore(
        private val prefs: android.content.SharedPreferences,
    ) : BlobStore {
        override fun read(): String? = prefs.getString(PREF_ENCRYPTED_KEY, null)

        @Suppress("ApplySharedPref") // deliberate commit(): key persistence must be durable
        override fun write(value: String?): Boolean {
            val editor = prefs.edit()
            if (value == null) editor.remove(PREF_ENCRYPTED_KEY) else editor.putString(PREF_ENCRYPTED_KEY, value)
            return editor.commit()
        }
    }

    /**
     * Android Keystore AES-256-GCM cipher with a dedicated alias.
     * The blob format is: ivLen(1) || iv || ciphertext+tag.
     */
    class KeystoreSecretCipher(
        private val keyAlias: String = KEY_ALIAS,
    ) : SecretCipher {
        private val keyStore: KeyStore
            get() = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

        override fun encrypt(plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val ciphertext = cipher.doFinal(plain)
            val iv = cipher.iv
            val packed = ByteArray(1 + iv.size + ciphertext.size)
            packed[0] = iv.size.toByte()
            iv.copyInto(packed, destinationOffset = 1)
            ciphertext.copyInto(packed, destinationOffset = 1 + iv.size)
            return packed
        }

        override fun decrypt(blob: ByteArray): ByteArray? {
            return try {
                require(blob.size > 1 + 12)
                val ivLength = blob[0].toInt() and 0xFF
                require(ivLength in 12..16 && blob.size > 1 + ivLength)
                val iv = blob.copyOfRange(1, 1 + ivLength)
                val ciphertext = blob.copyOfRange(1 + ivLength, blob.size)
                val secretKey = keyStore.getKey(keyAlias, null) as SecretKey?
                if (secretKey == null) {
                    check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { "Keystore returned no key" }
                    return null
                }
                Cipher.getInstance(TRANSFORMATION).run {
                    init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
                    doFinal(ciphertext)
                }
            } catch (_: BadPaddingException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: KeyPermanentlyInvalidatedException) {
                null
            }
        }

        private fun getOrCreateKey(): SecretKey {
            (keyStore.getKey(keyAlias, null) as SecretKey?)?.let { return it }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            generator.init(
                KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(KEY_BITS)
                    .build()
            )
            return generator.generateKey()
        }
    }

    companion object {
        const val KEY_ALIAS = "evensteven_phoneblock_key_v1"
        const val PREFS_NAME = "phoneblock_secret_store"
        const val PREF_ENCRYPTED_KEY = "encrypted_api_key_v1"
        private const val TAG = "PhoneBlockKeyStore"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_BITS = 256
        private const val GCM_TAG_BITS = 128

        private fun logWarn(token: String) {
            try {
                Log.w(TAG, token)
            } catch (_: RuntimeException) {
                // Android Log stubs throw in host JVM tests; the constant token is still the only message.
            }
        }
    }
}
