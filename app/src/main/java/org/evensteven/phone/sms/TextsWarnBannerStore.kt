package org.evensteven.phone.sms

import android.content.Context

/**
 * ES-SMS23 open-thread Texts Warn banner state: delivery's recorded
 * AllowWithWarn decision, persisted at intake so the conversation UI can
 * show the same effective decision without re-running any list matching.
 *
 * One row per carrier thread key, holding the warn list name and the
 * decision-state version it was recorded under. A row is current only while
 * its recorded version equals the repository's current decision version, so
 * any decision-relevant settings change (Texts mode/override, screening
 * config, contacts/protected save) invalidates every banner the same frame;
 * the next Warn message re-records under the new version.
 */
object TextsWarnBannerStore {

    private const val PREFS = "evensteven_texts_warn_banner"
    private const val SEP = "\u001f"
    private const val KEY_VERSION = "__warn_version"

    /**
     * Decision-state version flow, persisted inside this store's own prefs
     * file so a settings restore cannot roll it back: stale decisions stay
     * stale across restarts and restores.
     */
    val versionFlow: kotlinx.coroutines.flow.MutableStateFlow<Int> =
        kotlinx.coroutines.flow.MutableStateFlow(0)

    /**
     * Live-arrival revision: bumped by every record/drop so an already-open
     * thread recomposes and re-reads its banner (the prefs write alone never
     * reaches Compose).
     */
    val revision: kotlinx.coroutines.flow.MutableStateFlow<Int> =
        kotlinx.coroutines.flow.MutableStateFlow(0)

    private fun prefs(context: Context): android.content.SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun touch() {
        revision.value = revision.value + 1
    }

    /** Bump the persisted decision-state version (never rewinds). */
    fun bumpVersion(context: Context) {
        val next = prefs(context).getInt(KEY_VERSION, 0) + 1
        prefs(context).edit().putInt(KEY_VERSION, next).commit()
        versionFlow.value = next
    }

    /** Load the persisted version (app start / first access). */
    fun loadVersion(context: Context) {
        versionFlow.value = prefs(context).getInt(KEY_VERSION, 0)
    }

    /** Record (or refresh) the Warn decision for one carrier thread. */
    fun record(context: Context, threadKey: String, listName: String, version: Int) {
        prefs(context).edit()
            .putString(threadKey, listName + SEP + version)
            .apply()
        touch()
    }

    /**
     * The current Warn list name for the thread, or null when no recorded
     * AllowWithWarn decision is current under [version]. Wrong version
     * (settings changed after intake), no row (never Warn, or blocked/
     * protected/master-off decisions) all answer null.
     */
    fun banner(context: Context, threadKey: String, version: Int): String? {
        val raw = prefs(context).getString(threadKey, null) ?: return null
        val sep = raw.indexOf(SEP)
        if (sep < 0) return null
        val recorded = raw.substring(sep + 1).toIntOrNull() ?: return null
        if (recorded != version) return null
        return raw.substring(0, sep).takeIf { it.isNotEmpty() }
    }

    /** Drop one thread's banner (thread deleted or cleared). */
    fun drop(context: Context, threadKey: String) {
        prefs(context).edit().remove(threadKey).apply()
        touch()
    }
}
