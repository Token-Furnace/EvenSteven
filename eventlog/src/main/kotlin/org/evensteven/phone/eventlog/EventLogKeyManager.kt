package org.evensteven.phone.eventlog

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Result of loading the SQLCipher passphrase. */
sealed interface KeyLoad {
    /** [passphrase] is the random 32-byte SQLCipher key; the caller must not log it. */
    class Ready(val passphrase: ByteArray) : KeyLoad

    /** Key material cannot be used; never regenerate here (see [EventLogKeyManager]). */
    data class Quarantined(val reason: String) : KeyLoad
}

/**
 * Android Keystore wrapper for the SQLCipher database key.
 *
 * Mechanism (deliberately the same as `SipAccountRepository`, one keystore
 * scheme, per the #851 plan), but with its OWN alias and prefs file:
 * - alias `evensteven_eventlog_key_v1` (distinct from the SIP account alias
 *   `evensteven_sip_key_v1`), AndroidKeyStore provider, AES-256-GCM
 *   (`AES/GCM/NoPadding`).
 * - a random 32-byte database key is generated with [SecureRandom], wrapped
 *   by the Keystore key, and the `ivLen || iv || ciphertext` blob is stored
 *   Base64 (NO_WRAP) in a dedicated prefs file.
 *
 * Sources: developer.android.com "Android Keystore system" (keys never leave
 * the TEE/StrongBox, key material is non-exportable) and
 * `KeyGenParameterSpec` (AES/GCM, 256-bit, no padding); NIST SP 800-38D is the
 * GCM specification (never reuse an IV - a new Cipher init per wrap gives a
 * fresh random IV).
 *
 * Key-loss rule (Steve's #851 decision): if the alias is gone or the blob
 * does not unwrap, this class does NOT delete-and-recreate the key (unlike
 * `SipAccountRepository.encrypt()`): it reports [KeyLoad.Quarantined] so the
 * database can be set aside and writes refused. Only [reset] - reachable from
 * an explicit user action in a later slice - replaces the key material.
 *
 * Threat model (kept honest): this protects data at rest against offline file
 * access (stolen backup, copied DB, another app reading the files). It does NOT
 * protect against a rooted or fully compromised unlocked device - the Keystore
 * key has no `setUserAuthenticationRequired` flag (deliberate: a dialer must log
 * in the background, same as the SIP account key). The database sits in
 * `noBackupFilesDir`; the prefs blob may still be backed up, but the Keystore
 * key is non-exportable, so a restore unwraps nothing and correctly lands in
 * QUARANTINE instead of silently wiping.
 */
class EventLogKeyManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val keyStore: KeyStore =
        KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    /** Loads the passphrase, creating fresh key material only on a true first run. */
    fun load(): KeyLoad {
        // A recorded quarantine is sticky across restarts: an open failure with a
        // still-unwrappable key would otherwise look READY next launch and create
        // a fresh empty database beside the set-aside one (a silent reset).
        val blob = prefs.getString(PREF_WRAPPED_KEY, null)
        val dataExists = EventLogDatabase.databaseFile(appContext).exists() ||
            EventLogQuarantine.hasSetAside(appContext)
        val unwrapped = blob?.let(::tryUnwrap)
        return when (
            KeyDecision.decide(
                blobExists = blob != null,
                unwrapSucceeded = unwrapped != null,
                databaseExists = dataExists,
                quarantineMarked = prefs.getBoolean(PREF_QUARANTINED, false),
            )
        ) {
            EventLogKeyState.READY -> KeyLoad.Ready(unwrapped!!)
            EventLogKeyState.FIRST_RUN -> KeyLoad.Ready(createFreshKey())
            EventLogKeyState.QUARANTINED -> KeyLoad.Quarantined(
                when {
                    prefs.getBoolean(PREF_QUARANTINED, false) ->
                        "quarantined earlier; explicit reset required"
                    blob == null -> "database exists but the wrapped key is missing"
                    else -> "wrapped key does not unwrap (keystore alias missing, key invalidated, or blob corrupt)"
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
     * Explicit destructive reset (future "Clear event log" action): drops the
     * alias, the wrapped blob and the quarantine marker, removes the set-aside
     * copies and creates brand-new key material. Only an explicit user action
     * may call this.
     */
    fun reset(): ByteArray {
        runCatching { keyStore.deleteEntry(KEY_ALIAS) }
        prefs.edit().remove(PREF_WRAPPED_KEY).remove(PREF_QUARANTINED).apply()
        EventLogQuarantine.deleteSetAside(appContext)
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
        // commit(): a lost wrapped key while the DB is written would make the
        // log unreadable, so fail here rather than after the first insert.
        check(
            prefs.edit()
                .putString(PREF_WRAPPED_KEY, Base64.encodeToString(packed, Base64.NO_WRAP))
                .commit()
        ) { "could not persist the wrapped event-log key" }
        return databaseKey
    }

    private fun getOrCreateKey(): SecretKey {
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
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

    /** Returns null on ANY failure - the caller quarantines, it never recreates. */
    private fun tryUnwrap(blob: String): ByteArray? = try {
        val packed = Base64.decode(blob, Base64.NO_WRAP)
        require(packed.size > 1 + 12)
        val ivLength = packed[0].toInt() and 0xFF
        require(ivLength in 12..16 && packed.size > 1 + ivLength)
        val iv = packed.copyOfRange(1, 1 + ivLength)
        val ciphertext = packed.copyOfRange(1 + ivLength, packed.size)
        val secretKey = (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
            ?: return null
        Cipher.getInstance(TRANSFORMATION).run {
            init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            doFinal(ciphertext)
        }
    } catch (e: Exception) {
        null
    }

    companion object {
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "evensteven_eventlog_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val PREFS_NAME = "eventlog_key_store"
        const val PREF_WRAPPED_KEY = "wrapped_db_key_v1"
        const val PREF_QUARANTINED = "quarantined_v1"

        /** AES-256: the SQLCipher key is 32 random bytes. */
        const val DB_KEY_BYTES = 32
        const val KEY_BITS = 256
        const val GCM_TAG_BITS = 128
    }
}
