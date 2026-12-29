package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.SipMediaEncryption

/** Pure transport resolution and swap planning for unified call actions. */
object UnifiedCallActionPlanner {

    enum class SwapAction {
        CELLULAR_SWAP,
        CELLULAR_HOLD_SIP_UNHOLD,
        SIP_HOLD_CELLULAR_TOGGLE,
        /** #1056: two SIP legs — hold the active one, resume the held one. */
        SIP_SWAP,
        /**
         * #1050: both legs ringing — Swap only flips which call
         * Answer/Decline act on (coordinator front state). Never
         * hold/resume: resuming a ringing SIP leg answers it.
         */
        FLIP_RINGING_FRONT,
        NONE
    }

    /** Result of [planMerge] (issue #59 staging; not consumed by the coordinator yet). */
    enum class MergeAction {
        NONE,
        SIP_STAGE,
        SIP_MERGE_READY
    }

    /**
     * Minimal pure leg snapshot consumed by [planMerge].
     *
     * The planner's existing entry points consume only scalar
     * transport/phase values, and neither `UnifiedCallInfo` nor
     * `SecondaryCallInfo` carries transport + phase + account +
     * required encryption + holdability together (`SecondaryCallInfo`
     * has no account or encryption field), so merge staging takes
     * this descriptor instead of a call-info type.
     *
     * [requiredEncryption] is the leg's required mode, or null when no
     * mode is required/stated; null only matches null (see [planMerge]).
     */
    data class MergeLegDescriptor(
        val transport: CallTransportType,
        val phase: CallPhase,
        val accountId: String?,
        val requiredEncryption: SipMediaEncryption?,
        val holdable: Boolean
    )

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
        transportHint: CallTransportType? = null,
        sipSecondaryCallId: String? = null
    ): CallTransportType? {
        if (callId == null) return transportHint ?: primaryTransport
        if (callId.isBlank()) return null
        // A transport hint narrows the eligible calls. It cannot establish identity.
        if (transportHint != CallTransportType.CELLULAR &&
            (callId == sipCallId || callId == sipSecondaryCallId)
        ) {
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
        secondaryTransport: CallTransportType?,
        secondaryPhase: CallPhase? = null,
        primaryPhase: CallPhase? = null
    ): SwapAction {
        val primaryRinging = primaryPhase == CallPhase.INCOMING || primaryPhase == CallPhase.RINGING
        val secondaryRinging = secondaryPhase == CallPhase.INCOMING || secondaryPhase == CallPhase.RINGING
        return when {
            // #1050: both legs ringing — flip the front call only; never
            // hold/resume (resuming a ringing SIP leg answers it).
            primaryRinging && secondaryRinging -> SwapAction.FLIP_RINGING_FRONT
            // A single ringing leg can be answered or declined, not held
            // or resumed onto/from.
            primaryRinging || secondaryRinging -> SwapAction.NONE
        primaryTransport == CallTransportType.CELLULAR &&
            secondaryTransport == CallTransportType.CELLULAR -> SwapAction.CELLULAR_SWAP
        primaryTransport == CallTransportType.CELLULAR &&
            secondaryTransport == CallTransportType.SIP -> SwapAction.CELLULAR_HOLD_SIP_UNHOLD
        primaryTransport == CallTransportType.SIP &&
            secondaryTransport == CallTransportType.CELLULAR -> SwapAction.SIP_HOLD_CELLULAR_TOGGLE
        // #1056: SIP+SIP swap (was NONE — the button did nothing).
        primaryTransport == CallTransportType.SIP &&
            secondaryTransport == CallTransportType.SIP -> SwapAction.SIP_SWAP
            else -> SwapAction.NONE
        }
    }

    /**
     * #449: pure sequencing decisions for a swap between a SIP leg and a
     * cellular leg. The coordinator must never act on the second leg before
     * the first leg's hold is confirmed, and must never leave both legs active.
     */
    object CrossTransportSwapPolicy {
        enum class Step {
            /** Issue the SIP hold; do not touch cellular yet. */
            HOLD_SIP_FIRST,

            /**
             * A SIP hold/resume is already in flight but UNCONFIRMED: wait for
             * its confirmation signal, do not touch cellular. Acting on a
             * pending hold violates never-act-before-confirmed (#462 review).
             */
            WAIT_SIP_HOLD,

            /** SIP hold is CONFIRMED held: flip the cellular leg. */
            TOGGLE_CELLULAR,

            /** Cellular is held: resume SIP. */
            RESUME_SIP,

            /** Cellular hold not confirmed yet: wait, keep SIP held. */
            WAIT_CELLULAR_HOLD,

            /** The hold did not confirm: leave the other leg untouched. */
            ABORT
        }

        /**
         * First step when the SIP leg is primary and the cellular leg is secondary.
         * Cellular is flipped ONLY on a confirmed SIP hold: `sipHoldPending`
         * means a hold/resume is in flight and unconfirmed, so the coordinator
         * must wait for the confirmation signal (or its expiry), never toggle.
         */
        fun sipPrimaryStep(sipIsOnHold: Boolean, sipHoldPending: Boolean): Step = when {
            sipHoldPending -> Step.WAIT_SIP_HOLD
            sipIsOnHold -> Step.TOGGLE_CELLULAR
            else -> Step.HOLD_SIP_FIRST
        }

        /** Continuation after the SIP hold signal: only a confirmed hold flips cellular. */
        fun afterSipHoldSignal(holdConfirmed: Boolean): Step =
            if (holdConfirmed) Step.TOGGLE_CELLULAR else Step.ABORT

        /** First step when the cellular leg is primary and the SIP leg is secondary. */
        fun cellularPrimaryStep(cellularPhase: CallPhase?): Step =
            if (cellularPhase == CallPhase.ON_HOLD) Step.RESUME_SIP else Step.WAIT_CELLULAR_HOLD

        /** Auto-resume when the active leg on one transport ends. */
        fun resumeSipAfterCellularEnd(cellularEnded: Boolean, sipIsOnHold: Boolean): Boolean =
            cellularEnded && sipIsOnHold

        /**
         * #1056: a waiting resume of a SIP leg is dropped while a SIM call talks or
         * is being placed, so the two never talk at once. A SIM call that only
         * rings leaves SIP live (#827).
         */
        fun simCallBlocksSipResume(cellularPhase: CallPhase?): Boolean =
            cellularPhase == CallPhase.DIALING || cellularPhase == CallPhase.CONNECTING ||
                cellularPhase == CallPhase.ACTIVE

        fun resumeCellularAfterSipEnd(sipEnded: Boolean, cellularPhase: CallPhase?): Boolean =
            sipEnded && cellularPhase == CallPhase.ON_HOLD
    }

    /**
     * Pure SIP conference staging predicate (issue #59 fix 1; no caller
     * consumes it yet — coordinator second-leg staging is a later fix).
     *
     * Acceptance flow encoded: hold the 1st SIP call, place one
     * additional call on the selected account, merge only after the
     * 2nd leg connects and the user confirms.
     *
     * Truth table, evaluated top to bottom. Common gate — any failure
     * returns [MergeAction.NONE]:
     * - both legs are SIP transport;
     * - both `accountId` values are non-blank and exactly equal;
     * - `requiredEncryption` values are exactly equal (both null, or
     *   the same enum value; null vs NONE does not match);
     * - the primary leg is holdable;
     * - the primary phase is ACTIVE or ON_HOLD.
     *
     * Then, by secondary phase:
     * - ACTIVE -> [MergeAction.SIP_MERGE_READY]: the secondary leg is
     *   connected, so merge may be offered for explicit confirmation
     *   (primary ACTIVE, or ON_HOLD after being held to stage the
     *   second leg);
     * - CONNECTING -> [MergeAction.SIP_STAGE]: ready for dial/hold
     *   staging — the primary can be held (or already is) while the
     *   second leg connects, but it is not mergeable yet;
     * - any other secondary phase (RINGING, INCOMING, DIALING, IDLE,
     *   ON_HOLD, DISCONNECTING, ENDED) -> [MergeAction.NONE].
     *
     * Only the primary's holdability is consulted; the secondary is
     * never the leg that gets held to stage a merge.
     */
    fun planMerge(primary: MergeLegDescriptor, secondary: MergeLegDescriptor): MergeAction {
        if (primary.transport != CallTransportType.SIP ||
            secondary.transport != CallTransportType.SIP
        ) {
            return MergeAction.NONE
        }
        val primaryAccount = primary.accountId
        if (primaryAccount.isNullOrBlank() || primaryAccount != secondary.accountId) {
            return MergeAction.NONE
        }
        if (primary.requiredEncryption != secondary.requiredEncryption) {
            return MergeAction.NONE
        }
        if (!primary.holdable) return MergeAction.NONE
        if (primary.phase != CallPhase.ACTIVE && primary.phase != CallPhase.ON_HOLD) {
            return MergeAction.NONE
        }
        return when (secondary.phase) {
            CallPhase.ACTIVE -> MergeAction.SIP_MERGE_READY
            CallPhase.CONNECTING -> MergeAction.SIP_STAGE
            else -> MergeAction.NONE
        }
    }

    /**
     * #827: an active SIP call is parked only when the user answers the waiting
     * SIM call, never when it merely rings. Ringing leaves SIP live both ways,
     * with just the call-waiting tone.
     */
    fun shouldPauseSipOnCellularAnswer(sipPhase: CallPhase?, sipIsOnHold: Boolean): Boolean =
        sipPhase == CallPhase.ACTIVE && !sipIsOnHold

    fun shouldStopCustomRingback(cellPhase: CallPhase?): Boolean =
        cellPhase != CallPhase.DIALING && cellPhase != CallPhase.CONNECTING
}

// Top-level alias for the nested enum (same underlying type).
typealias SwapAction = UnifiedCallActionPlanner.SwapAction

// Top-level aliases for the nested merge types (same underlying types).
typealias MergeAction = UnifiedCallActionPlanner.MergeAction
typealias MergeLegDescriptor = UnifiedCallActionPlanner.MergeLegDescriptor
