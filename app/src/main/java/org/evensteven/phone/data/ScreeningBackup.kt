package org.evensteven.phone.data

import org.evensteven.phone.ring.RingAccountKeys
import org.evensteven.phone.screening.ScreeningActions

private fun isSimHandle(line: String) = line.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX)

/**
 * The call screening choices in [prefs] as a backup holds them ([ScreeningActions.forBackup]),
 * and without the lines named by a SIM handle id unless [includeSimHandles].
 */
internal fun screeningForBackup(prefs: Map<String, Any?>, includeSimHandles: Boolean): Map<String, Any?> {
    val stored = prefs[ScreeningConfigCodec.KEY_ACTIONS] as? String ?: return prefs
    // First forBackup: it has to see the choices of the lines that are left out.
    val actions = ScreeningActions.decode(stored).forBackup().filterLines { includeSimHandles || !isSimHandle(it) }
    return prefs + (ScreeningConfigCodec.KEY_ACTIONS to actions.encode())
}

/** [restored] plus the choices in [current] for this phone's SIM handles. */
internal fun withSimHandleChoices(restored: Map<String, Any>, current: ScreeningActions): Map<String, Any> {
    val kept = current.filterLines(::isSimHandle)
    if (kept == ScreeningActions()) return restored
    // Decoding first also migrates the switches of a backup from an older version.
    val actions = ScreeningConfigCodec.decode(restored).actions + kept
    return restored + (ScreeningConfigCodec.KEY_ACTIONS to actions.encode())
}
