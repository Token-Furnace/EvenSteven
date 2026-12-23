package org.evensteven.phone.eventlog

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Result of loading one encrypted store's SQLCipher passphrase. */
sealed interface KeyLoad {
    /** [passphrase] is the random 32-byte SQLCipher key; the caller must not log it. */
    class Ready(val passphrase: ByteArray) : KeyLoad

    /** Key material cannot be used; never regenerate here (see [EncryptedStoreKeyManager]). */
    data class Quarantined(val reason: String) : KeyLoad
}

/**
 * Identity of one encrypted store's key material: its Keystore alias, the
 * private prefs file holding the wrapped key, the wrapped-key entry name and
 * the database file the key belongs to.
 *
 * Every store gets its OWN spec (distinct alias and prefs entry): a lost or
 * corrupt key, or an explicit reset, of one store must never make another
 * store unreadable. The wrapping mechanism itself is shared - that is the
 * "one encrypted foundation": SQLCipher whole-database encryption with a
 * random 32-byte key wrapped by AndroidKeyStore AES-256-GCM.
 */
data class StoreKeySpec(
    val alias: String,
    val prefsName: String,
    val wrappedKeyPref: String,
    val databaseFile: File,
)

/**
 * Android Keystore wrapper for one store's SQLCipher database key.
 *
 * Mechanism (deliberately the same as `SipAccountRepository`, one keystore
 * scheme, per the #851 plan), parameterized by [StoreKeySpec]:
 * - AndroidKeyStore provider, AES-256-GCM (`AES/GCM/NoPadding`).
 * - a random 32-byte database key is generated with [SecureRandom], wrapped
 *   by the Keystore key, and the `ivLen || iv || ciphertext` blob is stored
 *   Base64 (NO_WRAP) in the store's dedicated prefs file.
 *
 * Sources: developer.android.com "Android Keystore system" (keys never leave
 * the TEE/StrongBox, key material is non-exportable) and
 * `KeyGenParameterSpec` (AES/GCM, 256-bit, no padding); NIST SP 800-38D is the
 * GCM specification (never reuse an IV - a new Cipher init per wrap gives a
 * fresh random IV).
 *
 * Key-loss rule (Steve's #851 decision): if the alias is gone or the blob does
 * not unwrap, this class does NOT delete-and-recreate the key: it reports
 * [KeyLoad.Quarantined] so the database can be set aside and writes refused.
 * Only [reset] - reachable from an explicit user action - replaces the key.
 *
 * Threat model (kept honest): this protects data at rest against offline file
 * access (stolen backup, copied DB, another app reading the files). It does
 * NOT protect against a rooted or fully compromised unlocked device - the
 * Keystore key has no `setUserAuthenticationRequired` flag (deliberate: a
 * dialer must work in the background). The database sits in
 * `noBackupFilesDir`; the prefs blob may still be backed up, but the Keystore
 * key is non-exportable, so a restore unwraps nothing and correctly lands in
 * QUARANTINE instead of silently wiping.
 */
class EncryptedStoreKeyManager(
    context: Context,
    private val spec: StoreKeySpec,
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(spec.prefsName, Context.MODE_PRIVATE)
    private val keyStore: KeyStore =
        KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    /** Loads the passphrase, creating fresh key material only on a true first run. */
    fun load(): KeyLoad {
        val blob = prefs.getString(spec.wrappedKeyPref, null)
        // A recorded quarantine is sticky across restarts: a set-aside database
        // or a recorded failure must never look like a first run (a silent reset).
        val databaseExists = spec.databaseFile.exists() ||
            EncryptedStoreQuarantine.hasSetAside(spec.databaseFile)
        val marked = prefs.getBoolean(PREF_QUARANTINED, false)
        val unwrapped = blob?.let(::tryUnwrap)
        return when (KeyDecision.decide(blob != null, unwrapped != null, databaseExists, marked)) {
            EventLogKeyState.READY -> KeyLoad.Ready(unwrapped!!)
            EventLogKeyState.FIRST_RUN -> KeyLoad.Ready(createFreshKey())
            EventLogKeyState.QUARANTINED -> KeyLoad.Quarantined(
                when {
                    marked -> "quarantined earlier; explicit reset required"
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
     * Explicit destructive reset (a future "Clear this store" action): drops
     * the alias and the wrapped blob, then creates brand-new key material.
     * Callers must also delete/set aside the old database files.
     */
    fun reset(): ByteArray {
        try {
            keyStore.deleteEntry(spec.alias)
        } catch (_: Exception) {
            // A missing alias is not an error: reset is the explicit recovery path.
        }
        prefs.edit().remove(spec.wrappedKeyPref).remove(PREF_QUARANTINED).apply()
        EncryptedStoreQuarantine.deleteSetAside(spec.databaseFile)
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
        // store unreadable, so fail here rather than after the first insert.
        check(
            prefs.edit()
                .putString(spec.wrappedKeyPref, Base64.encodeToString(packed, Base64.NO_WRAP))
                .commit()
        ) { "could not persist the wrapped database key for ${spec.prefsName}" }
        return databaseKey
    }

    private fun getOrCreateKey(): SecretKey {
        (keyStore.getEntry(spec.alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(
                spec.alias,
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
        val secretKey = (keyStore.getEntry(spec.alias, null) as? KeyStore.SecretKeyEntry)?.secretKey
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
        const val TRANSFORMATION = "AES/GCM/NoPadding"

        const val PREF_QUARANTINED = "quarantined_v1"

        /** AES-256: the SQLCipher key is 32 random bytes. */
        const val DB_KEY_BYTES = 32
        const val KEY_BITS = 256
        const val GCM_TAG_BITS = 128
    }
}
