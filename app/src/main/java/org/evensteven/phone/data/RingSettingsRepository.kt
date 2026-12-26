package org.evensteven.phone.data

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.data.backup.PrefsCheckpoint
import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingSettingsCodec
import org.evensteven.phone.ui.ring.RingTone
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.json.JSONObject
import java.io.File

/**
 * Persistence for per-account ring settings (#844).
 *
 * One SharedPreferences entry per account (`ring.<accountKey>`), encoded by
 * the pure [RingSettingsCodec]. Custom tones are copied into
 * `filesDir/ringtones/` exactly like [org.evensteven.phone.service.CustomRingbackManager]
 * copies ringback audio, so a picked file survives restarts and content-URI
 * permission expiry. Settings survive app updates (SharedPreferences + app
 * files dir); settings backup (#783) goes through [exportBackup]/[restoreBackup].
 */
class RingSettingsRepository(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(readAll())
    val settings: StateFlow<Map<String, AccountRingSettings>> = _settings.asStateFlow()

    fun get(accountKey: String): AccountRingSettings =
        _settings.value[accountKey] ?: AccountRingSettings.DEFAULT

    fun set(accountKey: String, value: AccountRingSettings) {
        if (accountKey.isBlank()) return
        // #844 audit: never store settings under the refused markers or the
        // shared sim:unknown fallback - one unidentifiable line could then
        // bleed into another line's miss (ring-time refuses these keys, but a
        // stored entry must not exist to read back either).
        if (accountKey == RingAccountKeys.SIM_UNKNOWN ||
            accountKey == RingAccountKeys.SIM_UNKNOWN_REFUSED ||
            accountKey == RingAccountKeys.SIP_UNKNOWN_REFUSED
        ) return
        prefs.edit().putString(KEY_PREFIX + accountKey, RingSettingsCodec.encode(value)).apply()
        _settings.value = _settings.value + (accountKey to value)
    }

    fun reset(accountKey: String) {
        prefs.edit().remove(KEY_PREFIX + accountKey).apply()
        _settings.value = _settings.value - accountKey
    }

    fun all(): Map<String, AccountRingSettings> = _settings.value

    /**
     * Copies [uri] into app storage for [accountKey] and returns the absolute
     * path. It does not change the account's settings: the caller decides
     * (the settings dialog applies it on Save, so Cancel really cancels).
     */
    fun importCustomTone(accountKey: String, uri: Uri): Result<String> = runCatching {
        val displayName = AudioFileStore.displayName(appContext, uri)
        val ext = displayName.substringAfterLast('.', "mp3").lowercase()
            .filter { it.isLetterOrDigit() }.ifBlank { "mp3" }
        val base = displayName.substringBeforeLast('.', displayName)
            .filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            .take(40).ifBlank { "tone" }
        val dir = File(appContext.filesDir, TONES_DIR).apply { mkdirs() }
        val destFile = File(dir, sanitize(accountKey) + "__" + base + "." + ext)

        AudioFileStore.copyTo(appContext, uri, destFile)

        Log.i(TAG, "custom ring copied account=$accountKey file=${destFile.name} bytes=${destFile.length()}")
        destFile.absolutePath
    }

    /** Absolute path of the account's custom tone, or null when it has none. */
    fun customTonePath(accountKey: String): String? =
        (get(accountKey).tone as? RingTone.Custom)?.path

    fun clearCustomTone(accountKey: String) {
        customTonePath(accountKey)?.let { runCatching { File(it).delete() } }
        set(accountKey, get(accountKey).copy(tone = RingTone.SystemDefault))
    }

    /**
     * Settings backup (#783). A custom tone is a file in this install's storage and is not
     * copied: the entry is marked, and the line falls back to the system ringtone after a
     * reinstall. Keys holding a SIM handle id (can be the ICCID) only go into a
     * passphrase-protected file ([includeSimHandles]).
     */
    fun exportBackup(includeSimHandles: Boolean): JSONObject {
        val out = JSONObject()
        for ((key, value) in _settings.value) {
            if (!includeSimHandles && key.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX)) continue
            val custom = value.tone is RingTone.Custom
            val portable = if (custom) value.copy(tone = RingTone.SystemDefault) else value
            out.put(key, JSONObject().put("ring", RingSettingsCodec.encode(portable)).put("customTone", custom))
        }
        return out
    }

    /** True when every entry of [backup] can be read; used to validate before any write. */
    fun canRestoreBackup(backup: JSONObject): Boolean = pureCanRestoreBackup(backup)

    /** Captures the stored ring settings; the returned action puts them back after a failed restore. */
    fun checkpoint(): () -> Unit {
        val stored = PrefsCheckpoint(prefs)
        val before = _settings.value
        return {
            stored.rollback()
            _settings.value = before
        }
    }

    /**
     * Replaces all ring settings with [backup]; a custom tone file still present on this install
     * stays in use. A file without a passphrase carries no SIM entries ([exportBackup]), so with
     * [keepSimEntries] the ones on this phone stay. False when the write failed; the caller then undoes it with [checkpoint].
     */
    fun restoreBackup(backup: JSONObject, keepSimEntries: Boolean): Boolean {
        val restored = pureRestoreEntries(
            backup = backup,
            stored = _settings.value,
            keepSimEntries = keepSimEntries,
            currentTone = { key -> get(key).tone },
        )
        val edit = prefs.edit().clear()
        restored.forEach { (key, value) -> edit.putString(KEY_PREFIX + key, RingSettingsCodec.encode(value)) }
        if (!edit.commit()) return false
        _settings.value = restored
        return true
    }

    private fun readAll(): Map<String, AccountRingSettings> =
        prefs.all.entries.mapNotNull { (key, value) ->
            if (!key.startsWith(KEY_PREFIX) || value !is String) return@mapNotNull null
            key.removePrefix(KEY_PREFIX) to RingSettingsCodec.decode(value)
        }.toMap()

    private fun sanitize(accountKey: String): String =
        accountKey.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }
            .joinToString("")
            .take(64)

    companion object {
        private const val TAG = "RingSettings"
        private const val PREFS_NAME = "evensteven_ring_settings"
        private const val KEY_PREFIX = "ring."
        private const val TONES_DIR = "ringtones"

        /** Pure form of [canRestoreBackup]: every entry decodes; a missing/blank `ring` field is a refusal. */
        fun pureCanRestoreBackup(backup: JSONObject): Boolean = runCatching {
            backup.keys().forEach {
                val entry = backup.getJSONObject(it)
                RingSettingsCodec.decode(entry.getString("ring"))
            }
        }.isSuccess

        /**
         * Pure form of the restore merge: which entries survive and what tone each
         * keeps. [stored] is the current settings map (keys that keep SIM entries
         * filter), [currentTone] reads one entry's live custom tone file.
         */
        fun pureRestoreEntries(
            backup: JSONObject,
            stored: Map<String, AccountRingSettings>,
            keepSimEntries: Boolean,
            currentTone: (String) -> RingTone?,
        ): Map<String, AccountRingSettings> {
            val kept = if (keepSimEntries) stored.filterKeys { it.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX) } else emptyMap()
            val restored = backup.keys().asSequence().associateWith { key ->
                val entry = backup.getJSONObject(key)
                val value = RingSettingsCodec.decode(entry.getString("ring"))
                val present = currentTone(key) as? RingTone.Custom
                if (entry.optBoolean("customTone") && present != null) value.copy(tone = present) else value
            }
            return kept + restored
        }
    }
}
