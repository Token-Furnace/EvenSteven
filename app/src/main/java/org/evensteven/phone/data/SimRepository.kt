package org.evensteven.phone.data

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.telecom.PhoneAccountHandle
import org.evensteven.phone.data.backup.PrefsCheckpoint
import org.evensteven.phone.ui.ring.RingAccountKeys
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.userIdFromHandleString
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.resolveLegacy

data class SimInventory(
    val status: SimStatus,
    val bindings: List<BoundSimLine<PhoneAccountHandle>> = emptyList(),
    val discoveryError: String? = null,
    val androidRefusedRead: Boolean = false,
    /** True when active-SIM mapping/metadata was uncertain, so complete country
     *  coverage cannot be proven even if surviving bindings look complete. */
    val coverageUncertain: Boolean = false,
) {
    val lines = bindings.map { it.descriptor }
    /** Distinct SIM home countries; null when coverage is incomplete (any
     *  unreadable country), so callers fail closed instead of trusting a
     *  partial map. */
    val countries: Map<Int, String>? =
        if (coverageUncertain) null else bindings.subscriptionCountries()
    /** Per-subscription countries for usable lines only. Intentionally partial:
     *  SMS/history region resolution keeps working for surviving lines even when
     *  complete coverage is unknown. Never use for contact-lookup gating. */
    val knownCountries: Map<Int, String> = bindings.knownSubscriptionCountries()
}

/**
 * Maps a discovery pass to the settings inventory. Kept pure so the refusal
 * mapping (SecurityException metadata vs genuine null vs unrelated failure) is
 * testable without Android services. [androidRefusedRead] is carried through;
 * the banner decision is driven by it in [simRoleReadFailure].
 */
internal fun inventoryFor(
    bindings: List<BoundSimLine<PhoneAccountHandle>>,
    metadataError: String?,
    androidRefusedRead: Boolean,
    refusalError: String? = null,
    coverageUncertain: Boolean = false,
): SimInventory = when {
    bindings.isEmpty() -> SimInventory(
        simDiscoveryStatus(bindings.size, metadataError),
        discoveryError = if (androidRefusedRead) refusalError else metadataError,
        androidRefusedRead = androidRefusedRead,
        coverageUncertain = coverageUncertain,
    )
    bindings.distinctBy { it.descriptor.id }.size != bindings.size -> SimInventory(SimStatus.UNAVAILABLE, coverageUncertain = coverageUncertain)
    else -> SimInventory(SimStatus.READY, bindings, coverageUncertain = coverageUncertain)
}

class SimRepository internal constructor(
    context: Context,
    private val discoveryFactory: (Context) -> SimDiscovery,
) {
    private val app = context.applicationContext
    private val discovery = discoveryFactory(app)

    constructor(context: Context) : this(context, { SimDiscovery(it) }) {}

    private val prefs = app.getSharedPreferences("evensteven_sim_prefs", Context.MODE_PRIVATE)
    private val current = MutableStateFlow(load())
    val inventory = current.asStateFlow()

    @Synchronized
    fun refreshSims(): SimInventory = load().also { current.value = it }

    private fun canRead() =
        app.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    private fun load(): SimInventory {
        if (!canRead()) return SimInventory(SimStatus.RESTRICTED)
        return try {
            val result = discovery.read()
            val discovered = result.lines
            val candidates = discovered.map { it.descriptor.id }
            val bindings = discovered.map { line ->
                val id = line.descriptor.id
                val slotIndex = line.descriptor.slotIndex
                val name = customNameForLoad(
                    id,
                    candidates,
                    line.descriptor.systemLabel,
                    slotIndex
                )
                line.copy(
                    descriptor = line.descriptor.copy(
                        customName = name,
                        carrierFallbackSuppressed = carrierFallbackSuppressed(id, slotIndex)
                    )
                )
            }
            if (!canRead()) return SimInventory(SimStatus.RESTRICTED)
            inventoryFor(bindings, result.metadataError, result.androidRefusedRead, result.refusalError, result.uncertainCoverage)
        } catch (error: SecurityException) {
            SimInventory(SimStatus.RESTRICTED, discoveryError = error.message)
        } catch (_: RuntimeException) {
            SimInventory(SimStatus.UNAVAILABLE)
        }
    }

    fun getCustomName(id: CallLineId.Sim): String =
        prefs.getString(customNameKey(id), "").orEmpty()

    fun setCustomName(id: CallLineId.Sim, customName: String, slotIndex: Int) {
        val cleaned = customName.trim()
        prefs.edit().apply {
            // An explicit rename/clear supersedes any pre-v2 name for this
            // class+id, so a stale legacy value cannot resurrect later.
            remove(legacyCustomNameKey(CallLineId.LegacySim(id.componentClassName, id.handleId)))
            if (cleaned.isEmpty()) {
                remove(customNameKey(id))
                remove(slotNameKey(slotIndex))
                remove(userSetKey(id))
                putBoolean(slotClearedKey(slotIndex), true)
            } else {
                putString(customNameKey(id), cleaned)
                putBoolean(userSetKey(id), true)
                remove(slotClearedKey(slotIndex))
                if (slotIndex >= 0) putString(slotNameKey(slotIndex), cleaned)
            }
        }.apply()
        refreshSims()
    }

    /** Settings backup (#783): the user's own SIM names. Keys contain the SIM handle id, so only for protected files. */
    fun exportCustomNames(): JSONObject = JSONObject().also { out ->
        prefs.all.forEach { (key, value) -> if (key.startsWith(NAME_PREFIX) && value is String) out.put(key, value) }
    }

    /** True when every entry of [names] is usable; used to validate before any write. */
    fun canRestoreCustomNames(names: JSONObject): Boolean =
        names.keys().asSequence().all { it.startsWith(NAME_PREFIX) && names.opt(it) is String }

    /** Captures the stored names; the returned action puts them back after a failed restore. */
    fun checkpoint(): () -> Unit {
        val stored = PrefsCheckpoint(prefs)
        return {
            stored.rollback()
            refreshSims()
        }
    }

    /** False when the write failed; the caller then undoes it with [checkpoint]. */
    fun restoreCustomNames(names: JSONObject): Boolean {
        val edit = prefs.edit().clear()
        names.keys().forEach { edit.putString(it, names.getString(it)) }
        if (!edit.commit()) return false
        refreshSims()
        return true
    }

    fun revalidateHandle(selected: SimInventory, id: CallLineId.Sim): PhoneAccountHandle? =
        selected.bindings.singleOrNull { it.descriptor.id == id }
            ?.revalidate { refreshSims().bindings }

    fun findHandle(id: CallLineId.Sim): PhoneAccountHandle? {
        if (!canRead()) return null
        return current.value.bindings.singleOrNull { it.descriptor.id == id }?.handle
    }

    fun resolveLabelForHandle(handle: PhoneAccountHandle?): String {
        if (handle == null || !canRead()) return "SIM"
        return current.value.bindings.singleOrNull { it.handle == handle }?.descriptor?.effectiveLabel
            ?: getCustomName(handle.lineId()).ifBlank { "SIM" }
    }

    fun resolveBySystemLogIds(componentName: String?, accountId: String?): Pair<CallLineId.Sim?, String> {
        if (accountId.isNullOrBlank() || !canRead()) return null to "SIM"
        val component = componentName?.let(ComponentName::unflattenFromString)
        val className = component?.className ?: componentName
        val match = current.value.bindings.singleOrNull {
            it.handle.id == accountId && when {
                component != null -> it.handle.componentName == component
                className.isNullOrBlank() -> true
                else -> it.handle.componentName.className == className
            }
        }
        if (match != null) return match.descriptor.id to match.descriptor.effectiveLabel
        if (className.isNullOrBlank()) return null to "SIM"
        // No current-account match: never fabricate a reduced lineId for a
        // possibly-removed SIM (a later same-class+id SIM could inherit it).
        // lineId is null (display label only): prefer a v2 custom name keyed
        // by the full parsed component under the current user, then the
        // pre-v2 custom name for this class+id, else "SIM".
        val byComponent = component?.let {
            getCustomName(
                CallLineId.Sim(
                    packageName = it.packageName,
                    componentClassName = it.className,
                    handleId = accountId,
                    userId = userIdFromHandleString(Process.myUserHandle().toString())
                )
            )
        }.orEmpty()
        val label = byComponent.ifBlank {
            legacyCustomName(CallLineId.LegacySim(className, accountId))
        }
        return null to label.ifBlank { "SIM" }
    }

    private fun customNameKey(id: CallLineId.Sim) = NAME_PREFIX + id.storageKey
    private fun legacyCustomNameKey(legacy: CallLineId.LegacySim) = NAME_PREFIX + legacy.storageKey
    private fun slotNameKey(slotIndex: Int) = "sim_slot_name_$slotIndex"
    private fun slotClearedKey(slotIndex: Int) = "sim_slot_cleared_$slotIndex"
    private fun userSetKey(id: CallLineId.Sim) = "sim_user_set_" + id.storageKey
    private fun slotIndexKey(id: CallLineId.Sim) = "sim_slot_index_" + id.storageKey
    private fun seededKey(id: CallLineId.Sim) = "sim_seeded_" + id.storageKey

    private fun legacyCustomName(legacy: CallLineId.LegacySim): String =
        prefs.getString(legacyCustomNameKey(legacy), "").orEmpty()

    /** Looks up the slot index for a SIM id, falling back to a stored mapping if the SIM is not currently bound. */
    fun slotIndexForId(id: CallLineId.Sim): Int {
        val fromBindings = current.value.bindings
            .firstOrNull { it.descriptor.id == id }
            ?.descriptor?.slotIndex
        if (fromBindings != null) return fromBindings
        return prefs.getInt(slotIndexKey(id), -1)
    }

    /** Stores the slot index for a SIM id so setCustomName can find it even when the SIM is not currently bound. */
    private fun storeSlotIndex(id: CallLineId.Sim, slotIndex: Int) {
        if (slotIndex >= 0) {
            prefs.edit().putInt(slotIndexKey(id), slotIndex).apply()
        }
    }

    /**
     * Load-time custom-name lookup with unique-only legacy migration: a v2
     * name wins; otherwise a pre-v2 name is adopted (and rewritten under the
     * v2 key, legacy key removed) only when [resolveLegacy] against the
     * freshly discovered candidates returns exactly this line. Ambiguous or
     * missing legacy values are left stored intact and yield no name.
     *
     * First-load seeding: when no custom name exists yet, the carrier name
     * from the subscription is stored as this SIM's name and persisted by
     * slot too (slot-seed persistence), so the slot's first label survives
     * SIM identity changes in that slot. A blank/unavailable carrier name
     * yields no stored name, so [SimLineDescriptor.effectiveLabel]
     * falls back to the localized "SIM N" slot label.
     *
     * Slot inheritance: when a SIM is replaced in the same slot (different
     * handleId, same slotIndex), the new SIM inherits the slot's persisted
     * label for same-slot display continuity: the first-setup carrier seed
     * (persisted by slot at first load) or the user's manual edit - never
     * the new carrier. A deliberate clear (slotClearedKey) or an unseeded
     * slot (blank first carrier) inherits nothing, so the replacement falls
     * back to the localized "SIM N" slot label. Per-SIM user names keep
     * following their identity across slot moves and replacement (the old
     * SIM's stored label is untouched by a replacement).
     *
     * The seed happens once per SIM identity and is never auto-updated
     * afterwards (no renaming on replacement, roaming, refresh, restart, or
     * carrier becoming available). Clearing the custom name restores the
     * "SIM N" numbered fallback.
     */
    // Visible for testing (SIM-NAME26 seeding logic)
    fun customNameForLoad(
        id: CallLineId.Sim,
        candidates: List<CallLineId.Sim>,
        carrierName: String,
        slotIndex: Int
    ): String {
        // 1. Existing custom name wins (user-set or previously seeded)
        val current = getCustomName(id)
        if (current.isNotBlank()) {
            storeSlotIndex(id, slotIndex)
            return current
        }

        // 2. Already seeded on first load - never auto-rename afterwards
        if (isSeeded(id)) return ""

        // 3. Slot inheritance: same-slot display continuity - a replacement SIM
        //    in the same slot inherits the slot's persisted label instead of
        //    seeding with the new carrier: the first-setup carrier seed
        //    (persisted by slot at first load) or the user's manual edit.
        //    Lead residual: Bell seeded on slot 1 then swap to Rogers must
        //    still show Bell. Deliberate clears (slotClearedKey) inherit
        //    nothing, so the replacement falls back to "SIM N".
        if (prefs.getBoolean(slotClearedKey(slotIndex), false)) return ""
        val inherited = getInheritedSlotName(slotIndex)
        if (inherited.isNotBlank()) {
            prefs.edit()
                .putString(customNameKey(id), inherited)
                .putBoolean(userSetKey(id), false)
                .apply()
            return inherited
        }

        // 4. Legacy migration: unique pre-v2 name adopted and rewritten under v2 key
        val legacy = CallLineId.LegacySim(id.componentClassName, id.handleId)
        if (resolveLegacy(legacy, candidates) != id) {
            markSeeded(id)
            return ""
        }
        val legacyName = legacyCustomName(legacy)
        if (legacyName.isNotBlank()) {
            prefs.edit()
                .putString(customNameKey(id), legacyName)
                .remove(legacyCustomNameKey(legacy))
                .apply()
            markSeeded(id)
            return legacyName
        }

        // 5. First-time seed: carrier name preferred, blank -> no stored name
        //    (effectiveLabel falls back to localized "SIM N")
        // If this slot already had a SIM seeded here (initial setup), don't
        // carrier-seed a replacement - return "" so effectiveLabel uses "SIM N".
        if (prefs.getBoolean(slotInitializedKey(slotIndex), false)) return ""
        markSeeded(id)
        storeSlotIndex(id, slotIndex)
        prefs.edit().putBoolean(slotInitializedKey(slotIndex), true).apply()
        val seed = carrierName.trim()
        if (seed.isNotBlank()) {
            val edit = prefs.edit().putString(customNameKey(id), seed)
            // Persist the slot's first label BY SLOT too (SIM-NAME26 persistence):
            // the first-setup carrier seed survives SIM identity changes in this
            // slot, so a replacement in the same slot keeps displaying it (lead
            // residual: Bell seeded on slot 1 then swap to Rogers still shows Bell).
            if (slotIndex >= 0) edit.putString(slotNameKey(slotIndex), seed)
            edit.apply()
            return seed
        }
        return ""
    }

    /** Retrieves the user-set name for a SIM slot, if one was previously stored. */
    private fun getInheritedSlotName(slotIndex: Int): String {
        return prefs.getString(slotNameKey(slotIndex), "").orEmpty()
    }

    /** Stores a user-set name for a SIM slot, so a replacement SIM in the same
     *  slot can inherit it. Called when a user sets or clears a SIM name. */
    private fun storeSlotName(slotIndex: Int, name: String) {
        if (name.isNotBlank()) {
            prefs.edit().putString(slotNameKey(slotIndex), name).apply()
        } else {
            prefs.edit().remove(slotNameKey(slotIndex)).apply()
        }
    }

    /** Key for tracking whether a slot has been initialized with a seeded SIM.
     *  Used to prevent carrier-name seeding on SIM replacement in the same slot. */
    private fun slotInitializedKey(slotIndex: Int) = "sim_slot_initialized_$slotIndex"

    /** Load-time display flag: the blank stored name is deliberate - the slot was
     *  cleared (slotClearedKey), or the SIM/slot was seed-checked with no name
     *  (seededKey, or an initialized slot with no persisted slot label) - so the
     *  live carrier label must never title the line through
     *  [SimLineDescriptor.effectiveLabel]'s systemLabel fallback: the numbered
     *  "SIM N" slot label wins even when a carrier label becomes available
     *  later. A never-named SIM keeps the carrier title (flag false). */
    private fun carrierFallbackSuppressed(id: CallLineId.Sim, slotIndex: Int): Boolean =
        prefs.getBoolean(slotClearedKey(slotIndex), false) ||
            isSeeded(id) ||
            (prefs.getBoolean(slotInitializedKey(slotIndex), false) &&
                getInheritedSlotName(slotIndex).isBlank())

    /** True when this SIM identity has already been seed-checked on first load. */
    private fun isSeeded(id: CallLineId.Sim): Boolean =
        prefs.getBoolean(seededKey(id), false)

    /** Marks this SIM identity as seed-checked so it is never auto-renamed again. */
    private fun markSeeded(id: CallLineId.Sim) {
        prefs.edit().putBoolean(seededKey(id), true).apply()
    }

    private companion object {
        const val NAME_PREFIX = "sim_name_"
    }
}

/** The key this SIM has in the ring and screening settings. */
internal val BoundSimLine<PhoneAccountHandle>.ringAccountKey: String
    get() = RingAccountKeys.sim(subscriptionId, descriptor.slotIndex, descriptor.id.handleId)
