package org.evensteven.phone.data

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingSettingsCodec
import org.evensteven.phone.ui.ring.RingTone
import java.io.File

/**
 * Persistence for per-account ring settings (#844).
 *
 * One SharedPreferences entry per account (`ring.<accountKey>`), encoded by
 * the pure [RingSettingsCodec]. Custom tones are copied into
 * `filesDir/ringtones/` exactly like [org.evensteven.phone.service.CustomRingbackManager]
 * copies ringback audio, so a picked file survives restarts and content-URI
 * permission expiry. Settings survive app updates (SharedPreferences + app
 * files dir); the app has no backup/export, so there is nothing else to hook.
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
    }
}
