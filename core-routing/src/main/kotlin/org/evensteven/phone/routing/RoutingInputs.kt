package org.evensteven.phone.routing

import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.resolveLegacy

enum class RoutingRegistrationState { UNREGISTERED, REGISTERING, REGISTERED, ERROR }
enum class RoutingListTapBehavior { SMART_REMEMBER, ALWAYS_SELECTED_LINE, ALWAYS_ASK }
enum class RoutingTapKind { RECENT, FAVORITE, CONTACT }
enum class RoutingSimServiceState { UNKNOWN, IN_SERVICE, OUT_OF_SERVICE, AIRPLANE_MODE, SIM_ABSENT }

data class SimRoutingLine(val storageKey: String, val handleId: String, val serviceState: RoutingSimServiceState = RoutingSimServiceState.UNKNOWN)

data class SipRoutingLine(
    val accountId: String,
    val domain: String,
    val enabled: Boolean,
    val registrationState: RoutingRegistrationState,
    val registrationDetail: String,
    val effectiveLabel: String
)

data class RoutingSnapshot(val sims: List<SimRoutingLine>, val sips: List<SipRoutingLine>) {
    val enabledSips: List<SipRoutingLine> get() = sips.filter { it.enabled }
    // Emergency calls retain the platform inventory's first matching SIM preference.
    fun emergencySim(storageKey: String): SimRoutingLine? = sims.firstOrNull { it.storageKey == storageKey }

    /**
     * Exact storage-key match first (duplicate exact keys → null, as before).
     * A pre-v2 `sim:<class>|<id>` key that matches nothing exactly resolves
     * only when it maps uniquely to one current full-identity candidate
     * ([resolveLegacy]); ambiguous or absent legacy keys resolve to null and
     * are never silently upgraded or first-matched.
     */
    fun findSim(storageKey: String): SimRoutingLine? {
        sims.singleOrNull { it.storageKey == storageKey }?.let { return it }
        val legacy = CallLineId.fromStorageKey(storageKey) as? CallLineId.LegacySim ?: return null
        val candidates = sims.mapNotNull {
            (CallLineId.fromStorageKey(it.storageKey) as? CallLineId.Sim)
        }
        val resolved = resolveLegacy(legacy, candidates) ?: return null
        return sims.singleOrNull { it.storageKey == resolved.storageKey }
    }
    fun findSip(accountId: String): SipRoutingLine? = sips.singleOrNull { it.accountId == accountId }

    val hasUsableCellular: Boolean get() = sims.any { it.serviceState == RoutingSimServiceState.UNKNOWN || it.serviceState == RoutingSimServiceState.IN_SERVICE }

    fun simUsable(state: RoutingSimServiceState): Boolean =
        state == RoutingSimServiceState.UNKNOWN || state == RoutingSimServiceState.IN_SERVICE
}

sealed interface RoutingLineRef {
    data class SimRef(val storageKey: String, val handleId: String) : RoutingLineRef
    data class SipRef(val accountId: String) : RoutingLineRef
    data object None : RoutingLineRef
}

data class RoutingPolicyInput(
    val forceEmergencyViaSim: Boolean = true,
    val emergencyNoSimLine: RoutingLineRef? = null,
    val listTapBehavior: RoutingListTapBehavior = RoutingListTapBehavior.SMART_REMEMBER
)
