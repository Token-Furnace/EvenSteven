package org.evensteven.phone.data

import org.evensteven.phone.ring.RingAccountKeys
import org.evensteven.phone.screening.ScreeningActions

private fun isSimHandle(line: String) = line.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX)

/**
 * The call screening choices in [prefs] as a backup holds them ([ScreeningActions.withPortableLookups]),
 * and without the lines named by a SIM handle id unless [includeSimHandles].
 */
internal fun screeningForBackup(prefs: Map<String, Any?>, includeSimHandles: Boolean): Map<String, Any?> {
    val stored = prefs[ScreeningConfigCodec.KEY_ACTIONS] as? String ?: return prefs
    // First the lookups: that step has to see the choices of the lines that are left out.
    val actions = ScreeningActions.decode(stored).withPortableLookups().filterLines { includeSimHandles || !isSimHandle(it) }
    return prefs + (ScreeningConfigCodec.KEY_ACTIONS to actions.encode())
}

/**
 * [restored] with only the lookups that are safe on this phone, whose choices are [current], and
 * with [keepSimHandles] plus the choices in [current] for this phone's SIM handles.
 */
internal fun screeningAfterRestore(
    restored: Map<String, Any>,
    current: ScreeningActions,
    keepSimHandles: Boolean,
): Map<String, Any> {
    // Decoding first also migrates the switches of a backup from an older version.
    val inFile = ScreeningConfigCodec.decode(restored).actions
    val kept = current.filterLines { keepSimHandles && isSimHandle(it) }
    val actions = inFile.withPortableLookups(current) + kept
    return if (actions == inFile) restored else restored + (ScreeningConfigCodec.KEY_ACTIONS to actions.encode())
}
