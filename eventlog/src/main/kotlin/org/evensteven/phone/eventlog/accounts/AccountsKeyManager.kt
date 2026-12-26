package org.evensteven.phone.eventlog.accounts

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import org.evensteven.phone.eventlog.EventLogKeyState
import org.evensteven.phone.eventlog.KeyDecision
import org.evensteven.phone.eventlog.LostKeyWatch
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Result of loading the SIP-accounts SQLCipher passphrase. */
sealed interface AccountsKeyLoad {
    /** [passphrase] is the random 32-byte SQLCipher key; never log it. */
    class Ready(val passphrase: ByteArray) : AccountsKeyLoad

    /** Key material cannot be used; never regenerate here (see [AccountsKeyManager]). */
    data class Quarantined(val reason: String) : AccountsKeyLoad
}

/**
 * Android Keystore wrapper for the SIP-accounts database key (#851 step 3).
 *
 * Same mechanism as [org.evensteven.phone.eventlog.EventLogKeyManager] and the
 * legacy `SipAccountRepository` (one keystore scheme, per the #851 plan), but
 * with its own alias and prefs file so each encrypted store has its own
 * key-loss blast radius:
 * - alias `evensteven_accounts_key_v1` (distinct from the event log's
 *   `evensteven_eventlog_key_v1` and the legacy `evensteven_sip_key_v1`),
 *   AndroidKeyStore provider, AES-256-GCM.
 * - random 32-byte database key wrapped by the Keystore key, stored as
 *   `ivLen || iv || ciphertext`, Base64 NO_WRAP, in a dedicated prefs file.
 *
 * Key-loss rule (Steve's #851 decision): a blob that does not unwrap, or a
 * database with no wrapped key, is QUARANTINED - the old files are set aside
 * and writes refused. This class never deletes and recreates the alias on
 * failure (the legacy store did, which could destroy recoverable data); only
 * [startFresh] from an explicit user action begins with a new key and alias.
 *
 * The wrapped-key prefs file may be backed up, but the Keystore key is
 * non-exportable, so a restore unwraps nothing and lands in QUARANTINE rather
 * than silently wiping.
 */
class AccountsKeyManager(context: Context) : AccountsKeys {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Asked for each time: an instance made before the Keystore service restarted never works again (#1002). */
    private val keyStore: KeyStore get() = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    /** Tells a passing Keystore error from a key that is still missing after a phone restart. */
    val lostKey = LostKeyWatch(appContext, prefs, PREF_KEY_MISSING)

    private val keyAlias: String get() = prefs.getString(PREF_KEY_ALIAS, null) ?: KEY_ALIAS

    /**
     * True when a wrapped database key is persisted. Used to refuse the
     * "key present but database missing" state (partial restore/file loss)
     * as QUARANTINE instead of silently opening an empty database.
     */
    fun hasWrappedKey(): Boolean = prefs.getString(PREF_WRAPPED_KEY, null) != null

    /** Loads the passphrase, creating fresh key material only on a true first run. */
    override fun wasOpened(): Boolean = prefs.getBoolean(PREF_DB_OPENED, false)

    override fun markOpened() {
        if (!wasOpened()) prefs.edit().putBoolean(PREF_DB_OPENED, true).commit()
    }

    override fun load(databaseExists: Boolean): AccountsKeyLoad {
        val blob = prefs.getString(PREF_WRAPPED_KEY, null)
        val unwrapped = blob?.let(::tryUnwrap)
        // Never opened and no file: nothing to lose, so an interrupted first run starts again (#947).
        if (!databaseExists && !wasOpened()) return AccountsKeyLoad.Ready(unwrapped ?: createFreshKey())
        return when (KeyDecision.decide(blob != null, unwrapped != null, databaseExists)) {
            EventLogKeyState.READY -> AccountsKeyLoad.Ready(unwrapped!!)
            EventLogKeyState.FIRST_RUN -> AccountsKeyLoad.Ready(createFreshKey())
            EventLogKeyState.QUARANTINED -> AccountsKeyLoad.Quarantined(
                if (blob == null) "database exists but the wrapped key is missing"
                else "wrapped key does not unwrap (keystore alias missing, key invalidated, or blob corrupt)"
            )
        }
    }

    /** Fingerprint of the older version's file at the last [startFresh]: its lines stay out (#1003). */
    val leftBehind: String? get() = prefs.getString(PREF_LEFT_BEHIND, null)

    /** True when the stored database key can be read (again). */
    fun isKeyUsable(): Boolean =
        runCatching { prefs.getString(PREF_WRAPPED_KEY, null)?.let(::tryUnwrap) }.getOrNull() != null

    /**
     * Explicit user action only: the next [load] makes a new key under a new alias. The
     * wrapped old key and its alias stay, so that the set-aside files can still be opened
     * if the old key comes back. [setAside] moves those files and runs before the switch; its
     * argument also names the kept key. [oldFile] becomes [leftBehind] in the same step as the
     * switch, so that a process that dies right after it does not import the old lines either.
     */
    fun startFresh(oldFile: String, setAside: (Long) -> Unit) {
        // If the process dies after the files moved, their absence must count as a loss.
        markOpened()
        val stamp = System.currentTimeMillis()
        prefs.getString(PREF_WRAPPED_KEY, null)?.let { blob ->
            check(
                prefs.edit().putString("$PREF_KEPT_KEY$stamp", blob).putString("$PREF_KEPT_ALIAS$stamp", keyAlias).commit()
            ) { "could not keep the old key" }
        }
        setAside(stamp)
        check(
            prefs.edit().remove(PREF_WRAPPED_KEY).remove(PREF_DB_OPENED)
                .putString(PREF_KEY_ALIAS, "${KEY_ALIAS}_$stamp").putString(PREF_LEFT_BEHIND, oldFile).commit()
        ) { "could not start a new key" }
        lostKey.found()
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
        ) { "could not persist the wrapped accounts key" }
        return databaseKey
    }

    private fun getOrCreateKey(): SecretKey {
        (keyStore.getKey(keyAlias, null) as SecretKey?)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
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
    private fun tryUnwrap(blob: String): ByteArray? {
        // Block body (not expression body): the missing-key branch below
        // returns early, which Kotlin forbids in expression-body functions.
        return try {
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
        val secretKey = keyStore.getKey(keyAlias, null) as SecretKey?
        if (secretKey == null) {
            lostKey.missing()
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { "Keystore returned no key" }
            return null
        }
        lostKey.found()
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
    }

    companion object {
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "evensteven_accounts_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val PREFS_NAME = "accounts_key_store"
        const val PREF_WRAPPED_KEY = "wrapped_db_key_v1"
        const val PREF_DB_OPENED = "db_opened_v1"
        const val PREF_KEY_ALIAS = "key_alias_v1"
        const val PREF_KEY_MISSING = "key_missing_boot_v1"
        const val PREF_LEFT_BEHIND = "old_file_left_behind_v1"
        const val PREF_KEPT_KEY = "kept_wrapped_db_key_"
        const val PREF_KEPT_ALIAS = "kept_key_alias_"

        /** AES-256: the SQLCipher key is 32 random bytes. */
        const val DB_KEY_BYTES = 32
        const val KEY_BITS = 256
        const val GCM_TAG_BITS = 128
    }
}
