package org.evensteven.phone.data

import org.evensteven.phone.ring.RingAccountKeys
import org.evensteven.phone.screening.ScreeningActions

private fun isSimHandle(line: String) = line.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX)

/**
 * The call screening choices in [prefs] as a backup holds them: without the lookups, which a restore
 * would not use ([ScreeningActions.withLookupsOf]), and without the lines named by a SIM handle id
 * unless [includeSimHandles].
 */
internal fun screeningForBackup(prefs: Map<String, Any?>, includeSimHandles: Boolean): Map<String, Any?> {
    val stored = prefs[ScreeningConfigCodec.KEY_ACTIONS] as? String ?: return prefs
    val actions = ScreeningActions.decode(stored).withoutLookups().filterLines { includeSimHandles || !isSimHandle(it) }
    return prefs + (ScreeningConfigCodec.KEY_ACTIONS to actions.encode())
}

/**
 * [restored] with the lookups this phone has in its choices [current], not those of the file, and
 * with [keepSimHandles] plus the choices in [current] for this phone's SIM handles. When the file
 * turns call screening on and it was off here ([wasEnabled]), no lookup starts with it.
 */
internal fun screeningAfterRestore(
    restored: Map<String, Any>,
    current: ScreeningActions,
    keepSimHandles: Boolean,
    wasEnabled: Boolean,
): Map<String, Any> {
    // Decoding first also migrates the switches of a backup from an older version.
    val config = ScreeningConfigCodec.decode(restored)
    val inFile = config.actions
    val lookupsHere = if (config.enabled && !wasEnabled) current.withoutActiveLookups() else current
    val kept = current.filterLines { keepSimHandles && isSimHandle(it) }
    val actions = (inFile + kept).withLookupsOf(lookupsHere)
    return if (actions == inFile) restored else restored + (ScreeningConfigCodec.KEY_ACTIONS to actions.encode())
}
