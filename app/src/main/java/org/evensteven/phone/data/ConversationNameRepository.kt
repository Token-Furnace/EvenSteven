package org.evensteven.phone.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.data.backup.PrefsCheckpoint
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Custom names for group conversations (#1113).
 *
 * Thread keys can carry phone numbers, so entries are stored under the hex
 * SHA-256 of the thread key (only hashes leave the device in a settings
 * backup). A group's key contains its sorted member set, so a changed member
 * set is a new thread and does not inherit the old name. Blank names are never
 * stored: setting a blank name clears the entry.
 */
class ConversationNameRepository internal constructor(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(
        (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    private val current = MutableStateFlow(load())

    /** Hashed thread key -> name, for every stored group name. */
    fun names(): StateFlow<Map<String, String>> = current.asStateFlow()

    fun nameFor(threadKey: String): String? =
        if (threadKey.isBlank()) null else current.value[keyFor(threadKey)]

    /**
     * Sets or clears the name of a group thread. Direct threads are never named
     * ([isGroup] false is a no-op returning false). A blank [rawName] removes
     * the entry. False when the write failed.
     */
    fun setGroupName(threadKey: String, rawName: String, isGroup: Boolean): Boolean {
        if (!isGroup || threadKey.isBlank()) return false
        val cleaned = rawName.trim()
        val key = keyFor(threadKey)
        val edit = prefs.edit()
        if (cleaned.isEmpty()) edit.remove(key) else edit.putString(key, cleaned)
        if (!edit.commit()) return false
        current.value = if (cleaned.isEmpty()) current.value - key else current.value + (key to cleaned)
        return true
    }

    /** Removes the name of [threadKey]; false when the write failed. */
    fun clearGroupName(threadKey: String): Boolean {
        if (threadKey.isBlank()) return false
        val key = keyFor(threadKey)
        if (!prefs.edit().remove(key).commit()) return false
        current.value = current.value - key
        return true
    }

    /** Settings backup: hashed key -> non-blank name; empty when there are none. */
    fun exportBackup(): JSONObject = JSONObject().also { out ->
        current.value.forEach { (key, value) ->
            if (key.isNotBlank() && value.isNotBlank()) out.put(key, value)
        }
    }

    /** True when every entry of [names] is a non-blank string under a non-blank key. */
    fun canRestoreBackup(names: JSONObject): Boolean =
        names.keys().asSequence().all { key ->
            key.isNotBlank() && (names.opt(key) as? String)?.isNotBlank() == true
        }

    /** Captures the stored names; the returned action puts them back after a failed restore. */
    fun checkpoint(): () -> Unit {
        val stored = PrefsCheckpoint(prefs)
        val before = current.value
        return {
            stored.rollback()
            current.value = before
        }
    }

    /** Replaces all names with [names]; false when the backup is damaged or the write failed. */
    fun restoreBackup(names: JSONObject): Boolean {
        if (!canRestoreBackup(names)) return false
        val restored = names.keys().asSequence().associateWith { names.getString(it) }
        val edit = prefs.edit().clear()
        restored.forEach { (key, value) -> edit.putString(key, value) }
        if (!edit.commit()) return false
        current.value = restored
        return true
    }

    private fun load(): Map<String, String> =
        prefs.all.entries.mapNotNull { (key, value) ->
            if (key.isBlank() || value !is String || value.isBlank()) return@mapNotNull null
            key to value
        }.toMap()

    private fun keyFor(threadKey: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(threadKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    companion object {
        const val PREFS_NAME = "evensteven_conversation_names"
    }
}
