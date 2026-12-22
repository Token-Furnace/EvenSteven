package org.evensteven.phone.data

import android.content.Context
import android.util.Base64
import org.evensteven.phone.eventlog.accounts.LegacyAccounts
import org.evensteven.phone.eventlog.accounts.MessageRelayRecord
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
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

    fun read(context: Context): LegacyAccounts? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.all.isEmpty()) return null

        fun value(name: String): String? = prefs.getString(name, null)?.let(::decrypt)
        fun json(name: String): JSONObject = JSONObject(value(name) ?: "{}")
        fun strings(name: String): Map<String, String> =
            json(name).let { all -> all.keys().asSequence().associateWith { all.getString(it) } }

        val records = SipAccountRecords.decode(value("accounts_enc") ?: "[]")
        val storedBadRows = JSONArray(value("accounts_quarantine_enc") ?: "[]")
        val badRows = (List(storedBadRows.length()) { storedBadRows.getString(it) } + records.quarantinedRowTexts)
            .distinct()
        val relays = json("message_relays_enc")
        return LegacyAccounts(
            accounts = records.accounts,
            relays = relays.keys().asSequence().associateWith { id ->
                relays.getJSONObject(id).let {
                    MessageRelayRecord(it.getString("url"), it.getString("token"), it.optString("cert"))
                }
            },
            voipMsTokens = strings("voipms_3cx_tokens_enc"),
            voipMsDids = strings("voipms_3cx_dids_enc"),
            values = listOfNotNull(
                value("ts_auth_key_enc")?.let { "ts_auth_key" to it },
                value("ntfy_auth_token_enc")?.let { "ntfy_auth_token" to it },
                value("webpush_keys_enc")?.let { "webpush_keys" to it },
            ).toMap(),
            unreadableRows = badRows.size,
        )
    }

    private fun decrypt(encoded: String): String {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = checkNotNull(keyStore.getKey(KEY_ALIAS, null) as SecretKey?) { "old accounts key unavailable" }
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        val ivLength = combined[0].toInt() and 0xFF
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, combined.copyOfRange(1, 1 + ivLength)))
        return String(cipher.doFinal(combined.copyOfRange(1 + ivLength, combined.size)), Charsets.UTF_8)
    }
}
