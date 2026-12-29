package org.evensteven.phone.data

import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.screening.ScreeningActions

private fun isSimHandle(line: String) = line.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX)

/**
 * #1588: a line storage key names a SIM by its prefixes (`sim:` legacy, `sim2:` v2, and the
 * slot/handle forms). The handle id inside can be the ICCID, so every SIM form stays out of a
 * readable file, a malformed or truncated one included.
 */
internal fun namesSimLine(storageKey: String): Boolean =
    storageKey.startsWith(RingAccountKeys.SIM_PREFIX) ||
        storageKey.startsWith(SIM2_PREFIX) ||
        storageKey.startsWith(RingAccountKeys.SIM_SLOT_PREFIX) ||
        storageKey.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX)

private const val SIM2_PREFIX = "sim2:"

/** #1588: the settings preferences holding a line storage key. */
private val LINE_STORAGE_KEYS = setOf(
    SettingsSnapshotMapper.KEY_SELECTED_LINE,
    SettingsSnapshotMapper.KEY_EMERGENCY_NO_SIM_LINE,
    SettingsSnapshotMapper.KEY_EMERGENCY_LINE_FAIL_LINE,
)

/**
 * #1588: [prefs] with the line keys that name a SIM dropped unless [includeSimHandles]; a
 * passphrase-protected file may carry them, a readable one never (the handle id can be the ICCID).
 */
internal fun lineKeysForBackup(prefs: Map<String, Any?>, includeSimHandles: Boolean): Map<String, Any?> {
    if (includeSimHandles) return prefs
    val out = prefs.toMutableMap()
    for (key in LINE_STORAGE_KEYS) {
        val stored = prefs[key] as? String ?: continue
        if (namesSimLine(stored)) out.remove(key)
    }
    return out
}

/**
 * #1588 plain import: a readable file never carries a SIM handle in a line key, so a legacy one
 * that embeds it has the key dropped before the merge instead of landing on this phone.
 */
internal fun plainImportLineKeys(file: Map<String, Any>): Map<String, Any> =
    file.filterKeys { key ->
        key !in LINE_STORAGE_KEYS || !namesSimLine(file[key] as? String ?: "")
    }

/**
 * The call screening choices in [prefs] as a backup holds them: without the lookups, which a restore
 * would not use ([ScreeningActions.withLookupsOffAs]), and without the lines named by a SIM handle id
 * unless [includeSimHandles].
 */
internal fun screeningForBackup(prefs: Map<String, Any?>, includeSimHandles: Boolean): Map<String, Any?> {
    val stored = prefs[ScreeningConfigCodec.KEY_ACTIONS] as? String ?: return prefs
    val actions = ScreeningActions.decode(stored).withoutLookups().filterLines { includeSimHandles || !isSimHandle(it) }
    return prefs + (ScreeningConfigCodec.KEY_ACTIONS to actions.encode())
}

/**
 * [restored] with no lookup on ([ScreeningActions.withLookupsOffAs]), and with [keepSimHandles]
 * plus the choices in [current] for this phone's SIM handles.
 */
internal fun screeningAfterRestore(
    restored: Map<String, Any>,
    current: ScreeningActions,
    keepSimHandles: Boolean,
): Map<String, Any> {
    // Decoding first also migrates the switches of a backup from an older version.
    val inFile = ScreeningConfigCodec.decode(restored).actions
    val kept = current.filterLines { keepSimHandles && isSimHandle(it) }
    val actions = (inFile + kept).withLookupsOffAs(current)
    return if (actions == inFile) restored else restored + (ScreeningConfigCodec.KEY_ACTIONS to actions.encode())
}
