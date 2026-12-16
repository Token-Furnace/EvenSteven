package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType

/** Pure transport resolution and swap planning for unified call actions. */
object UnifiedCallActionPlanner {

    enum class SwapAction {
        CELLULAR_SWAP,
        CELLULAR_HOLD_SIP_UNHOLD,
        SIP_HOLD_CELLULAR_TOGGLE,
        NONE
    }

    /**
     * Only an untargeted action may use the primary transport. An explicit
     * call ID must still belong to one of the current calls: a non-null
     * [callId] matching SIP/cellular wins, an unknown non-null id fails
     * closed (null) so an action is never applied to the wrong call
     * (main #43f0f8c), and a null [callId] falls through to
     * [primaryTransport] (or the transport hint).
     */
    fun resolveTransport(
        callId: String?,
        sipCallId: String?,
        cellularPrimaryId: String?,
        cellularSecondaryId: String?,
        primaryTransport: CallTransportType?,
        transportHint: CallTransportType? = null
    ): CallTransportType? {
        if (callId == null) return transportHint ?: primaryTransport
        if (callId.isBlank()) return null
        // A transport hint narrows the eligible calls. It cannot establish identity.
        if (transportHint != CallTransportType.CELLULAR && callId == sipCallId) {
            return CallTransportType.SIP
        }
        if (transportHint != CallTransportType.SIP &&
            (callId == cellularPrimaryId || callId == cellularSecondaryId)
        ) {
            return CallTransportType.CELLULAR
        }
        return null
    }

    fun planSwap(
        primaryTransport: CallTransportType?,
        secondaryTransport: CallTransportType?
    ): SwapAction = when {
        primaryTransport == CallTransportType.CELLULAR &&
            secondaryTransport == CallTransportType.CELLULAR -> SwapAction.CELLULAR_SWAP
        primaryTransport == CallTransportType.CELLULAR &&
            secondaryTransport == CallTransportType.SIP -> SwapAction.CELLULAR_HOLD_SIP_UNHOLD
        primaryTransport == CallTransportType.SIP &&
            secondaryTransport == CallTransportType.CELLULAR -> SwapAction.SIP_HOLD_CELLULAR_TOGGLE
        else -> SwapAction.NONE
    }

    fun shouldPauseSipOnCellularIncoming(sipPhase: CallPhase?, sipIsOnHold: Boolean): Boolean =
        sipPhase == CallPhase.ACTIVE && !sipIsOnHold

    fun shouldStopCustomRingback(cellPhase: CallPhase?): Boolean =
        cellPhase != CallPhase.DIALING && cellPhase != CallPhase.CONNECTING
}

// Top-level alias for the nested enum (same underlying type).
typealias SwapAction = UnifiedCallActionPlanner.SwapAction
