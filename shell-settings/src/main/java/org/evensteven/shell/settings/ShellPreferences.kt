package org.evensteven.shell.settings

import android.content.Context
import android.content.SharedPreferences
import org.evensteven.phone.model.ThemeMode

/**
 * Pre-feature shell preferences backed by the platform [SharedPreferences]
 * store shared with the full app (`evensteven_settings`), so existing user
 * data keeps its file name, key, value encoding and defaults.
 *
 * Only the theme preference is extracted here; feature preferences stay in
 * the app's `SettingsRepository`. Reading [themeMode] never writes; an
 * absent, null or unrecognised stored value falls back to
 * [ThemeMode.SYSTEM], exactly as the original repository did.
 */
class ShellPreferences internal constructor(private val prefs: SharedPreferences) {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    var themeMode: ThemeMode
        get() = runCatching {
            ThemeMode.valueOf(prefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.name) ?: ThemeMode.SYSTEM.name)
        }.getOrDefault(ThemeMode.SYSTEM)
        set(value) {
            prefs.edit().putString(KEY_THEME_MODE, value.name).apply()
        }

    companion object {
        private const val PREFS_NAME = "evensteven_settings"
        private const val KEY_THEME_MODE = "theme_mode"
    }
}
