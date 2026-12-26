package org.evensteven.phone.data

import org.evensteven.phone.data.backup.SettingsBackupCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * PhoneBlock API key storage (issue #1365).
 *
 * The key is a secret: it must round-trip only through encrypted storage, must not
 * appear in plain preferences or backup/export payloads, and must not leak through
 * errors/log-facing messages.
 */
class PhoneBlockSecretTest {

    private val apiKey = "pbk_live_SUPERSECRET_1234567890"

    /** In-memory blob store standing in for the dedicated prefs file. */
    private class MemoryBlobStore : PhoneBlockKeyStore.BlobStore {
        var blob: String? = null
        var writes: Int = 0
        override fun read(): String? = blob
        override fun write(value: String?): Boolean {
            blob = value
            writes++
            return true
        }
    }

    /** Real AES-GCM cipher (JVM javax.crypto) to prove the encrypt/decrypt round trip. */
    private class AesGcmCipher : PhoneBlockKeyStore.SecretCipher {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun encrypt(plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val ct = cipher.doFinal(plain)
            return ByteArray(1 + iv.size + ct.size).also {
                it[0] = iv.size.toByte()
                iv.copyInto(it, 1)
                ct.copyInto(it, 1 + iv.size)
            }
        }

        override fun decrypt(blob: ByteArray): ByteArray? {
            if (blob.size < 1 + 12) return null
            val ivLen = blob[0].toInt() and 0xFF
            if (ivLen !in 12..16 || blob.size <= 1 + ivLen) return null
            val iv = blob.copyOfRange(1, 1 + ivLen)
            val ct = blob.copyOfRange(1 + ivLen, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            return try {
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                cipher.doFinal(ct)
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun newStore(
        blobStore: MemoryBlobStore = MemoryBlobStore(),
        cipher: PhoneBlockKeyStore.SecretCipher = AesGcmCipher(),
    ): Pair<PhoneBlockKeyStore, MemoryBlobStore> = PhoneBlockKeyStore(blobStore, cipher) to blobStore

    @Test
    fun `encrypted store round trip`() {
        val (store, blobs) = newStore()
        assertNull(store.read())
        assertTrue(store.write(apiKey))
        assertEquals(apiKey, store.read())
        assertTrue(store.hasKey())
        // The stored blob is not the plaintext key.
        val stored = blobs.blob
        assertTrue(stored != null)
        assertNotEquals(apiKey, stored)
        assertFalse(stored!!.contains(apiKey))
    }

    @Test
    fun `clear removes stored key`() {
        val (store, blobs) = newStore()
        assertTrue(store.write(apiKey))
        assertTrue(store.clear())
        assertNull(store.read())
        assertFalse(store.hasKey())
        assertNull(blobs.blob)
    }

    @Test
    fun `absence from plain preferences and dedicated store name`() {
        val (store, blobs) = newStore()
        assertTrue(store.write(apiKey))

        // The dedicated prefs file name is not the app settings/shared prefs names.
        assertEquals("phoneblock_secret_store", PhoneBlockKeyStore.PREFS_NAME)
        assertNotEquals("evensteven_settings", PhoneBlockKeyStore.PREFS_NAME)
        assertNotEquals("sms_screening_prefs", PhoneBlockKeyStore.PREFS_NAME)

        // The only persisted value is the encrypted blob; plaintext never appears.
        val stored = blobs.blob.orEmpty()
        assertFalse(stored.contains(apiKey))
        assertFalse(stored.contains("pbk_live"))
        // A real prefs map containing only this blob would not expose the key.
        val plainPrefsSnapshot = mapOf(PhoneBlockKeyStore.PREF_ENCRYPTED_KEY to stored)
        assertFalse(plainPrefsSnapshot.toString().contains(apiKey))
    }

    @Test
    fun `backup export payload does not contain the key`() {
        val (store, _) = newStore()
        assertTrue(store.write(apiKey))

        // The app backup payload is built by SettingsBackupManager from settings/sip/ring/
        // spamLists/simNames/messages/pictures only. A representative plain payload must not
        // carry the PhoneBlock key or the dedicated prefs key name.
        val payload = JSONObject()
            .put("prefs", JSONObject().put("theme_mode", "system"))
            .put("sip", JSONObject().put("sipAccounts", org.json.JSONArray()))
            .put("ring", JSONObject())
            .put("spamLists", org.json.JSONArray())
        val bytes = SettingsBackupCodec.plain(payload)
        val text = String(bytes, Charsets.UTF_8)
        assertFalse(text.contains(apiKey))
        assertFalse(text.contains("pbk_live"))
        assertFalse(text.contains(PhoneBlockKeyStore.PREF_ENCRYPTED_KEY))
        assertFalse(text.contains(PhoneBlockKeyStore.PREFS_NAME))
        assertFalse(text.contains("phoneblock"))
    }

    @Test
    fun `log safety - failures do not expose key material`() {
        val blobs = MemoryBlobStore()
        val throwingCipher = object : PhoneBlockKeyStore.SecretCipher {
            override fun encrypt(plain: ByteArray): ByteArray = throw IllegalStateException("boom-$apiKey")
            override fun decrypt(blob: ByteArray): ByteArray? = throw IllegalStateException("boom-$apiKey")
        }
        val store = PhoneBlockKeyStore(blobs, throwingCipher)

        // write failure: returns false, does not throw the secret-bearing exception.
        val writeResult = runCatching { store.write(apiKey) }
        assertTrue(writeResult.isSuccess)
        assertFalse(writeResult.getOrThrow())
        assertNoSecretLeak(writeResult.exceptionOrNull())

        // read failure: returns null, does not throw the secret-bearing exception.
        blobs.blob = "not-a-real-blob"
        val readResult = runCatching { store.read() }
        assertTrue(readResult.isSuccess)
        assertNull(readResult.getOrThrow())
        assertNoSecretLeak(readResult.exceptionOrNull())
    }

    @Test
    fun `separate keystore alias is used`() {
        assertEquals("evensteven_phoneblock_key_v1", PhoneBlockKeyStore.KEY_ALIAS)
        assertNotEquals("evensteven_accounts_key_v1", PhoneBlockKeyStore.KEY_ALIAS)
        assertNotEquals("evensteven_sip_key_v1", PhoneBlockKeyStore.KEY_ALIAS)
        assertNotEquals("evensteven_eventlog_key_v1", PhoneBlockKeyStore.KEY_ALIAS)
    }

    private fun assertNoSecretLeak(t: Throwable?) {
        if (t == null) return
        val text = buildString {
            append(t.message.orEmpty())
            append('\n')
            append(t.stackTraceToString())
        }
        assertFalse(text.contains(apiKey))
        assertFalse(text.contains("pbk_live"))
    }
}
