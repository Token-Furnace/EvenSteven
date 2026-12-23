package org.evensteven.phone.data

import org.evensteven.phone.ring.RingAccountKeys
import org.evensteven.phone.screening.ScreeningActions

private fun isSimHandle(line: String) = line.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX)

/** [prefs] without the call screening choices of lines named by a SIM handle id. */
internal fun withoutSimHandles(prefs: Map<String, Any?>): Map<String, Any?> {
    val stored = prefs[ScreeningConfigCodec.KEY_ACTIONS] as? String ?: return prefs
    return prefs + (ScreeningConfigCodec.KEY_ACTIONS to ScreeningActions.decode(stored).filterLines { !isSimHandle(it) }.encode())
}

/** [restored] plus the choices in [current] for this phone's SIM handles. */
internal fun withSimHandleChoices(restored: Map<String, Any>, current: ScreeningActions): Map<String, Any> {
    val kept = current.filterLines(::isSimHandle)
    if (kept == ScreeningActions()) return restored
    // Decoding first also migrates the switches of a backup from an older version.
    val actions = ScreeningConfigCodec.decode(restored).actions + kept
    return restored + (ScreeningConfigCodec.KEY_ACTIONS to actions.encode())
}
