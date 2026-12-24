package org.evensteven.phone.data

import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.ScreeningActions

private fun isSimHandle(line: String) = line.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX)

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
/**
 * ES958 repair: the line key a restored choice may keep, or null when the
 * row must drop. A `sim:<subscription>` row is trusted only where the
 * file's line identity proves the same SIM here ([trustedSame] same
 * integer, [subRemap] proven move); a reused or unproven integer names a
 * possibly different SIM and drops, so the choice falls back to the
 * all-lines choice and never lands on the wrong SIM. Slot keys name a
 * slot, not a SIM, and always drop. Handle keys survive only a
 * protected restore ([keepSimHandles]) and only for a handle this phone
 * actually has ([hereHandles]). SIP lines, the all-lines key and the
 * unknown-SIM key are device-agnostic and always keep.
 */
internal fun remapSimLineKey(
    line: String,
    trustedSame: Set<Int>,
    subRemap: Map<Int, Int>,
    hereHandles: Set<String>,
    keepSimHandles: Boolean,
): String? = when {
    line == ScreeningActions.ALL_LINES || line.startsWith(RingAccountKeys.SIP_PREFIX) ||
        line == RingAccountKeys.SIM_UNKNOWN -> line
    line.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX) ->
        if (keepSimHandles && line.removePrefix(RingAccountKeys.SIM_HANDLE_PREFIX) in hereHandles) line else null
    line.startsWith(RingAccountKeys.SIM_SLOT_PREFIX) -> null
    line.startsWith(RingAccountKeys.SIM_PREFIX) -> {
        val sub = line.removePrefix(RingAccountKeys.SIM_PREFIX).toIntOrNull()
        when {
            sub == null -> null
            sub in trustedSame -> line
            sub in subRemap -> RingAccountKeys.SIM_PREFIX + subRemap.getValue(sub)
            else -> null
        }
    }
    else -> null
}

/**
 * [actions] with every IMPORTED line key remapped by [remapSimLineKey];
 * collisions keep the strictest choice. Lines not in [importedLines]
 * are this phone's own pre-restore choices and pass through untouched:
 * remapping them would erase or move local choices the file never
 * carried (ES958 repair review regression).
 */
internal fun remapSimLines(
    actions: ScreeningActions,
    trustedSame: Set<Int>,
    subRemap: Map<Int, Int>,
    hereHandles: Set<String>,
    keepSimHandles: Boolean,
    importedLines: Set<String>,
): ScreeningActions {
    val out = mutableMapOf<String, MutableMap<org.evensteven.phone.screening.CallRule, CallAction>>()
    for ((line, row) in actions.choices) {
        val mapped = if (line in importedLines) {
            remapSimLineKey(line, trustedSame, subRemap, hereHandles, keepSimHandles) ?: continue
        } else {
            line
        }
        val target = out.getOrPut(mapped) { mutableMapOf() }
        for ((rule, action) in row) {
            val prior = target[rule]
            if (prior == null || action.ordinal > prior.ordinal) target[rule] = action
        }
    }
    return ScreeningActions(out.mapValues { it.value.toMap() }.filterValues { it.isNotEmpty() })
}

/**
 * Per-list action map remapped by [remapSimLineKey]; collisions keep the
 * strictest choice. When [onlyLines] is given, only those lines (the
 * ones the backup file actually carried for this list) are remapped;
 * every other row is this phone's own kept choice and passes through
 * byte-identical.
 */
internal fun remapSimActionsMap(
    actions: Map<String, CallAction>,
    trustedSame: Set<Int>,
    subRemap: Map<Int, Int>,
    hereHandles: Set<String>,
    keepSimHandles: Boolean,
    onlyLines: Set<String>? = null,
): Map<String, CallAction> {
    val out = mutableMapOf<String, CallAction>()
    for ((line, action) in actions) {
        val mapped = if (onlyLines == null || line in onlyLines) {
            remapSimLineKey(line, trustedSame, subRemap, hereHandles, keepSimHandles) ?: continue
        } else {
            line
        }
        val prior = out[mapped]
        if (prior == null || action.ordinal > prior.ordinal) out[mapped] = action
    }
    return out
}

/**
 * ES958 repair: per-account ring settings remapped by [remapSimLineKey],
 * for IMPORTED keys only ([importedKeys] = the keys the backup file
 * carried). Keys this phone kept from before the restore pass through
 * untouched. A collision (two file lines proven onto one key here) is
 * ambiguous, so the imported entry drops entirely instead of picking
 * a winner; a collision with a kept local key drops the imported row
 * and preserves the local one.
 */
internal fun remapRingSimKeys(
    settings: Map<String, AccountRingSettings>,
    trustedSame: Set<Int>,
    subRemap: Map<Int, Int>,
    hereHandles: Set<String>,
    keepSimHandles: Boolean,
    importedKeys: Set<String>,
): Map<String, AccountRingSettings> {
    val out = mutableMapOf<String, AccountRingSettings>()
    // Local rows first, untouched; imported rows then remap into the
    // remaining space. An imported row landing on a local key drops;
    // two imported rows landing on one key both drop (ambiguous).
    // Non-SIM keys (the SCREENING tone key, any future device-agnostic
    // account key) are not lines at all: they pass through verbatim
    // imported or not, instead of dropping as unproven SIM rows.
    fun isSimKey(key: String) =
        key.startsWith(RingAccountKeys.SIM_PREFIX) ||
            key.startsWith(RingAccountKeys.SIM_SLOT_PREFIX) ||
            key.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX)
    for ((key, value) in settings) {
        if (key !in importedKeys || !isSimKey(key)) out[key] = value
    }
    val importedTargets = mutableSetOf<String>()
    val collided = mutableSetOf<String>()
    for ((key, value) in settings) {
        if (key !in importedKeys || !isSimKey(key)) continue
        val mapped = remapSimLineKey(key, trustedSame, subRemap, hereHandles, keepSimHandles) ?: continue
        if (mapped in out && mapped !in importedTargets) continue
        if (!importedTargets.add(mapped)) collided += mapped
        else out[mapped] = value
    }
    collided.forEach(out::remove)
    return out
}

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
