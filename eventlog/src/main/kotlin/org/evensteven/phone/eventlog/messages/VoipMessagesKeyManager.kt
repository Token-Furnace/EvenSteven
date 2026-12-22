package org.evensteven.phone.eventlog.messages

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import org.evensteven.phone.eventlog.EventLogKeyState
import org.evensteven.phone.eventlog.KeyDecision
import org.evensteven.phone.eventlog.KeyLoad
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore wrapper for the VoIP message database key.
 *
 * Same mechanism as [org.evensteven.phone.eventlog.EventLogKeyManager] (the one
 * #851 encrypted foundation: AES-256-GCM AndroidKeyStore wrap of a random
 * 32-byte SQLCipher key, Base64 `ivLen || iv || ciphertext` in dedicated
 * prefs), with its OWN alias and prefs file so the two databases fail
 * independently:
 * - alias `evensteven_messages_key_v1`
 * - prefs `messages_key_store`, entry `wrapped_db_key_v1`
 *
 * Key-loss rule (Steve's #851 decision, never a silent reset): if the alias is
 * gone or the blob does not unwrap, this class reports
 * [KeyLoad.Quarantined] - it never deletes and recreates key material while
 * data exists. Only [reset] (an explicit user action, not wired in this PR)
 * replaces it. The decision itself is the foundation's pure [KeyDecision];
 * set-aside data counts as existing data, so a quarantine is sticky until the
 * explicit reset.
 *
 * Threat model: protects data at rest against offline file access (stolen
 * backup, copied DB, another app). It does not protect against a rooted or
 * fully compromised unlocked device - the Keystore key has no
 * `setUserAuthenticationRequired` (a dialer must store messages in the
 * background, same trade-off as the event log and SIP account keys).
 */
class VoipMessagesKeyManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val keyStore: KeyStore =
        KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    /** Loads the passphrase, creating fresh key material only on a true first run. */
    fun load(): KeyLoad {
        // A recorded quarantine is sticky across restarts: an open failure with a
        // still-unwrappable key would otherwise look READY next launch and create
        // a fresh empty database beside the set-aside one (a silent reset).
        if (prefs.getBoolean(PREF_QUARANTINED, false)) {
            return KeyLoad.Quarantined("quarantined earlier; explicit reset required")
        }
        val blob = prefs.getString(PREF_WRAPPED_KEY, null)
        val dataExists = VoipMessagesDatabase.databaseFile(appContext).exists() ||
            VoipMessagesQuarantine.hasSetAside(appContext)
        val unwrapped = blob?.let(::tryUnwrap)
        return when (KeyDecision.decide(blob != null, unwrapped != null, dataExists)) {
            EventLogKeyState.READY -> KeyLoad.Ready(unwrapped!!)
            EventLogKeyState.FIRST_RUN -> KeyLoad.Ready(createFreshKey())
            EventLogKeyState.QUARANTINED -> KeyLoad.Quarantined(
                when {
                    blob == null -> "data exists but the wrapped message key is missing"
                    else -> "wrapped message key does not unwrap (keystore alias missing, key invalidated, or blob corrupt)"
                }
            )
        }
    }

    /**
     * Records that the store is quarantined. Kept until [reset]; a restart must
     * not reinterpret a still-valid key as permission to start fresh.
     */
    @Suppress("ApplySharedPref") // must be durable before the process can die
    fun markQuarantined() {
        prefs.edit().putBoolean(PREF_QUARANTINED, true).commit()
    }

    /**
     * Explicit destructive reset: drops the alias and the wrapped blob, removes
     * set-aside copies of the old database and creates brand-new key material.
     * Only an explicit user action may call this.
     */
    fun reset(): ByteArray {
        runCatching { keyStore.deleteEntry(KEY_ALIAS) }
        prefs.edit().remove(PREF_WRAPPED_KEY).remove(PREF_QUARANTINED).apply()
        VoipMessagesQuarantine.deleteSetAside(appContext)
        return createFreshKey()
    }

    @Suppress("ApplySharedPref") // deliberate commit(): the wrapped key must be durable before the DB is used
    private fun createFreshKey(): ByteArray {
        val databaseKey = ByteArray(DB_KEY_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ciphertext = cipher.doFinal(databaseKey)
        val iv = cipher.iv
        val packed = ByteArray(1 + iv.size + ciphertext.size)
        packed[0] = iv.size.toByte()
        iv.copyInto(packed, destinationOffset = 1)
        ciphertext.copyInto(packed, destinationOffset = 1 + iv.size)
        check(
            prefs.edit()
                .putString(PREF_WRAPPED_KEY, Base64.encodeToString(packed, Base64.NO_WRAP))
                .commit()
        ) { "could not persist the wrapped message key" }
        return databaseKey
    }

    private fun getOrCreateKey(): SecretKey {
        (keyStore.getKey(KEY_ALIAS, null) as SecretKey?)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .build()
        )
        return generator.generateKey()
    }

    /** Null when the key material is lost - the caller quarantines, it never recreates. */
    private fun tryUnwrap(blob: String): ByteArray? = try {
        val packed = Base64.decode(blob, Base64.NO_WRAP)
        require(packed.size > 1 + 12)
        val ivLength = packed[0].toInt() and 0xFF
        require(ivLength in 12..16 && packed.size > 1 + ivLength)
        val iv = packed.copyOfRange(1, 1 + ivLength)
        val ciphertext = packed.copyOfRange(1 + ivLength, packed.size)
        // getKey, not getEntry: AndroidKeyStore's getEntry answers null for any
        // Keystore error. From API 31 getKey is null only for a missing key; older
        // releases also answer null on temporary errors, so there a null is
        // "unavailable", never a lost key.
        val secretKey = keyStore.getKey(KEY_ALIAS, null) as SecretKey?
        if (secretKey == null) {
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { "Keystore returned no key" }
            return null
        }
        Cipher.getInstance(TRANSFORMATION).run {
            init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            doFinal(ciphertext)
        }
    } catch (e: BadPaddingException) {
        null // wrong or corrupt blob; other Keystore errors propagate as "unavailable"
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: KeyPermanentlyInvalidatedException) {
        null
    }

    companion object {
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "evensteven_messages_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val PREFS_NAME = "messages_key_store"
        const val PREF_WRAPPED_KEY = "wrapped_db_key_v1"
        const val PREF_QUARANTINED = "quarantined_v1"

        const val DB_KEY_BYTES = 32
        const val KEY_BITS = 256
        const val GCM_TAG_BITS = 128
    }
}
