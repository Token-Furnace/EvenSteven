package org.evensteven.phone.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.util.Base64
import org.evensteven.phone.eventlog.LostKeyWatch
import org.evensteven.phone.eventlog.accounts.LegacyAccounts
import org.evensteven.phone.eventlog.accounts.MessageRelayRecord
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Read-only reader of the pre-#851 `evensteven_sip_accounts` preferences, so
 * an update keeps the user's lines and tokens. It never writes, deletes or
 * creates a key: the old file and alias stay as they were.
 *
 * [read] returns null when there is nothing to import and throws when stored
 * data cannot be read, so that nothing is ever imported as "empty".
 */
internal object LegacySipAccountImport {
    const val PREFS_NAME = "evensteven_sip_accounts"
    const val KEY_ALIAS = "evensteven_sip_key_v1"

    /** Hash of the raw old file: it changes when an older app version writes to it. */
    fun fingerprint(context: Context): String {
        val all = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).all.toSortedMap()
        return MessageDigest.getInstance("SHA-256")
            .digest(all.entries.joinToString("\n") { "${it.key}=${it.value}" }.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    /** Records in [oldKey] whether the old key still opens the lines; does nothing without old data. */
    fun checkKey(context: Context, oldKey: LostKeyWatch) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.all.isNotEmpty()) runCatching { readLines(prefs, oldKey) }
    }

    fun read(context: Context, oldKey: LostKeyWatch): LegacyAccounts? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.all.isEmpty()) return null

        fun value(name: String): String? = prefs.getString(name, null)?.let { decrypt(it, oldKey) }

        // The old app carried on when one of these no longer decrypted (its key was
        // replaced), so that one item is skipped and counted, not the whole import.
        // A Keystore error still throws, which leaves the import pending.
        var lost = 0
        fun <T> optional(item: () -> T?): T? = try {
            item()
        } catch (e: Exception) {
            val permanent = e is BadPaddingException || e is JSONException ||
                e is IllegalArgumentException || e is IndexOutOfBoundsException ||
                e is KeyPermanentlyInvalidatedException || e is KeyMissingException
            if (!permanent) throw e
            lost++
            null
        }
        fun json(name: String): JSONObject? = optional { value(name)?.let(::JSONObject) }
        fun strings(name: String): Map<String, String> = optional {
            json(name)?.let { all -> all.keys().asSequence().associateWith { all.getString(it) } }
        }.orEmpty()

        // The lines themselves are not optional: unreadable means try again later.
        val records = SipAccountRecords.decode(readLines(prefs, oldKey) ?: "[]")
        val storedBadRows = optional {
            value("accounts_quarantine_enc")?.let(::JSONArray)?.let { rows -> List(rows.length()) { rows.getString(it) } }
        }.orEmpty()
        val badRows = (storedBadRows + records.quarantinedRowTexts).distinct()
        val relays = optional {
            json("message_relays_enc")?.let { all ->
                all.keys().asSequence().associateWith { id ->
                    all.getJSONObject(id).let {
                        MessageRelayRecord(it.getString("url"), it.getString("token"), it.optString("cert"))
                    }
                }
            }
        }.orEmpty()
        val tokens = strings("voipms_3cx_tokens_enc")
        val dids = strings("voipms_3cx_dids_enc")
        val values = listOf(
            "ts_auth_key" to "ts_auth_key_enc",
            "ntfy_auth_token" to "ntfy_auth_token_enc",
            "webpush_keys" to "webpush_keys_enc",
        ).mapNotNull { (name, old) -> optional { value(old) }?.let { name to it } }.toMap()
        // Everything that matters was read; without lines this is the only proof.
        oldKey.found()
        return LegacyAccounts(
            accounts = records.accounts,
            relays = relays,
            voipMsTokens = tokens,
            voipMsDids = dids,
            values = values,
            unreadableRows = badRows.size + lost,
        )
    }

    /**
     * The old app made a new key under the same alias when its key was lost. That key is there
     * but opens nothing, so only a line list that decrypts proves that the old key still works.
     */
    private fun readLines(prefs: SharedPreferences, oldKey: LostKeyWatch): String? = try {
        prefs.getString("accounts_enc", null)?.let { lines -> decrypt(lines, oldKey).also { oldKey.found() } }
    } catch (e: BadPaddingException) {
        oldKey.missing()
        throw e
    } catch (e: KeyPermanentlyInvalidatedException) {
        oldKey.missing()
        throw e
    }

    private class KeyMissingException : Exception("old accounts key is gone")

    private fun key(oldKey: LostKeyWatch): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = keyStore.getKey(KEY_ALIAS, null) as SecretKey?
        if (key == null) {
            oldKey.missing()
            // Before API 31 null can also be a temporary Keystore error.
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { "old accounts key unavailable" }
            throw KeyMissingException()
        }
        return key
    }

    private fun decrypt(encoded: String, oldKey: LostKeyWatch): String {
        val key = key(oldKey)
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        val ivLength = combined[0].toInt() and 0xFF
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, combined.copyOfRange(1, 1 + ivLength)))
        return String(cipher.doFinal(combined.copyOfRange(1 + ivLength, combined.size)), Charsets.UTF_8)
    }
}
