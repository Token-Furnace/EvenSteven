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
import org.evensteven.phone.eventlog.LostKeyWatch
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

    /** Asked for each time: an instance made before the Keystore service restarted never works again (#1002). */
    private val keyStore: KeyStore get() = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    /** Tells a passing Keystore error from a key that is still missing after a phone restart. */
    val lostKey = LostKeyWatch(appContext, prefs, PREF_KEY_MISSING)

    /** A reset starts a new alias, so an old key that comes back can still open the kept files. */
    private val keyAlias: String get() = prefs.getString(PREF_KEY_ALIAS, null) ?: KEY_ALIAS

    /** Loads the passphrase, creating fresh key material only on a true first run. */
    fun load(): KeyLoad {
        // A recorded quarantine is sticky across restarts: an open failure with a
        // still-unwrappable key would otherwise look READY next launch and create
        // a fresh empty database beside the set-aside one (a silent reset).
        if (prefs.getBoolean(PREF_QUARANTINED, false)) {
            return KeyLoad.Quarantined("quarantined earlier; explicit reset required")
        }
        val blob = prefs.getString(PREF_WRAPPED_KEY, null)
        // An empty file is a loss too: SQLite would open it as a new database without an error.
        val databaseExists = VoipMessagesDatabase.databaseFile(appContext).length() > 0
        val dataExists = databaseExists || VoipMessagesQuarantine.hasSetAside(appContext)
        val unwrapped = blob?.let(::tryUnwrap)
        if (prefs.getBoolean(PREF_DB_OPENED, false)) {
            // Opened before and gone now is a loss to report, not a first run.
            if (!databaseExists) return KeyLoad.Quarantined("database was opened before but is missing")
        } else if (!dataExists) {
            // Never opened: nothing to lose, so an interrupted first run starts again (#947).
            return KeyLoad.Ready(unwrapped ?: createFreshKey())
        }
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

    /** Records that the database exists, so that a missing file is seen as a loss. */
    @Suppress("ApplySharedPref")
    fun markOpened() {
        if (!prefs.getBoolean(PREF_DB_OPENED, false)) prefs.edit().putBoolean(PREF_DB_OPENED, true).commit()
    }

    /** True once the old plaintext store was imported or found absent (see [LegacyMessagesImport.copy]). */
    val isLegacySettled: Boolean get() = prefs.getBoolean(PREF_LEGACY_SETTLED, false)

    @Suppress("ApplySharedPref")
    fun markLegacySettled() {
        if (!isLegacySettled) prefs.edit().putBoolean(PREF_LEGACY_SETTLED, true).commit()
    }

    /** [LegacyMessagesImport.stamp] of an old file that was copied and checked but could not be removed yet. */
    val checkedLegacyFile: String? get() = prefs.getString(PREF_LEGACY_CHECKED, null)

    @Suppress("ApplySharedPref")
    fun markLegacyChecked(stamp: String) {
        prefs.edit().putString(PREF_LEGACY_CHECKED, stamp).commit()
    }

    /**
     * User action: when the stored key works (again), puts the set-aside files back and lifts the
     * quarantine, so that the next [load] opens them. A file that is really damaged is only set
     * aside again. False when nothing changed.
     */
    @Suppress("ApplySharedPref")
    fun restoreQuarantined(): Boolean {
        val usable = runCatching { prefs.getString(PREF_WRAPPED_KEY, null)?.let(::tryUnwrap) }.getOrNull() != null
        if (!usable || !VoipMessagesQuarantine.restore(appContext)) return false
        return prefs.edit().remove(PREF_QUARANTINED).commit()
    }

    /**
     * Explicit user reset: the next [load] starts with a new key and an empty
     * database. The set-aside files and their wrapped key are kept together under
     * a new name, the old Keystore alias stays, and the new key gets a new alias,
     * so nothing that may become readable again is destroyed.
     */
    @Suppress("ApplySharedPref")
    fun reset() {
        val stamp = System.currentTimeMillis()
        val blob = prefs.getString(PREF_WRAPPED_KEY, null)
        if (blob != null) {
            check(
                prefs.edit().putString("$PREF_KEPT_KEY$stamp", blob).putString("$PREF_KEPT_ALIAS$stamp", keyAlias).commit()
            ) { "could not keep the old key" }
        }
        // If the process dies while the files move, a returning key must not open an empty store.
        markQuarantined()
        VoipMessagesQuarantine.keepSetAside(appContext, stamp)
        check(
            prefs.edit().remove(PREF_WRAPPED_KEY).remove(PREF_QUARANTINED).remove(PREF_DB_OPENED)
                // The new store has none of the old texts, so an old file must be copied again.
                .remove(PREF_LEGACY_CHECKED)
                .putString(PREF_KEY_ALIAS, "${KEY_ALIAS}_$stamp").commit()
        ) { "could not start a new key" }
        lostKey.found()
    }

    @Suppress("ApplySharedPref") // deliberate commit(): the wrapped key must be durable before the DB is used
    private fun createFreshKey(): ByteArray {
        val databaseKey = ByteArray(DB_KEY_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        } catch (e: KeyPermanentlyInvalidatedException) {
            // This key can never open anything again, so replacing it loses nothing.
            keyStore.deleteEntry(keyAlias)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        }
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

    companion object {
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "evensteven_messages_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val PREFS_NAME = "messages_key_store"
        const val PREF_WRAPPED_KEY = "wrapped_db_key_v1"
        const val PREF_QUARANTINED = "quarantined_v1"
        const val PREF_DB_OPENED = "db_opened_v1"
        const val PREF_LEGACY_SETTLED = "legacy_settled_v1"
        const val PREF_LEGACY_CHECKED = "legacy_checked_file_v1"
        const val PREF_KEPT_KEY = "kept_wrapped_db_key_"
        const val PREF_KEPT_ALIAS = "kept_key_alias_"
        const val PREF_KEY_ALIAS = "key_alias_v1"
        const val PREF_KEY_MISSING = "key_missing_boot_v1"

        const val DB_KEY_BYTES = 32
        const val KEY_BITS = 256
        const val GCM_TAG_BITS = 128
    }
}
