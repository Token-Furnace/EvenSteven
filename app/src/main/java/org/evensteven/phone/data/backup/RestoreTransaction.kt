package org.evensteven.phone.data.backup

import android.content.SharedPreferences

/**
 * All-or-nothing over several stores (#783). Every checkpoint is taken before the first write;
 * when a step returns false or throws, that step and the ones before it are undone in reverse
 * order and the restore fails with [BackupFailure.WRITE_FAILED]. This covers failures, not the
 * process being killed halfway: Android has no commit that spans preference files.
 */
internal object RestoreTransaction {
    /** [checkpoint] captures the store as it is now and returns the action that puts it back. */
    class Step(val checkpoint: () -> (() -> Unit), val apply: () -> Boolean)

    fun run(steps: List<Step>) {
        // A store that cannot be read is a failed restore, not a damaged backup file.
        val undo = try {
            steps.map { it.checkpoint() }
        } catch (_: Exception) {
            throw BackupException(BackupFailure.WRITE_FAILED)
        }
        for ((index, step) in steps.withIndex()) {
            val applied = try {
                step.apply()
            } catch (_: Exception) {
                false
            }
            if (applied) continue
            // One failing undo must not keep the other stores from being put back.
            for (i in index downTo 0) runCatching { undo[i]() }
            throw BackupException(BackupFailure.WRITE_FAILED)
        }
    }
}

/** The raw entries of one preference file, encrypted values included as stored, so putting them back needs no key. */
internal class PrefsCheckpoint(private val prefs: SharedPreferences) {
    private val entries: Map<String, Any?> = prefs.all.mapValues { (_, v) -> if (v is Set<*>) v.toSet() else v }

    /**
     * A failed commit leaves the old file on disk but the new values in memory, so this is
     * right even when its own commit fails: memory is put back and the file was never replaced.
     */
    fun rollback() {
        prefs.edit().clear().putAll(entries).commit()
    }
}

@Suppress("UNCHECKED_CAST")
internal fun SharedPreferences.Editor.putAll(values: Map<String, Any?>): SharedPreferences.Editor {
    for ((k, v) in values) when (v) {
        is Boolean -> putBoolean(k, v)
        is String -> putString(k, v)
        is Int -> putInt(k, v)
        is Long -> putLong(k, v)
        is Float -> putFloat(k, v)
        is Set<*> -> putStringSet(k, v as Set<String>)
    }
    return this
}
