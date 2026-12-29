package org.evensteven.phone.routing

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SimServiceState

/**
 * Pure interface for emergency number detection so routing is 100% deterministic and unit-testable.
 */
fun interface EmergencyNumberDetector {
    fun isEmergencyNumber(normalizedNumber: String): Boolean
}

data class RoutingPolicy(
    val forceEmergencyViaSim: Boolean = true,
    val emergencyNoSimLine: CallLineId? = null,
    val listTapBehavior: ListTapBehavior = ListTapBehavior.SMART_REMEMBER
)

sealed class RouteDecision {
    /** Place a cellular call via an explicitly verified SIM card. */
    data class PlaceCellularCall(
        val sim: SimLineDescriptor,
        val number: String,
        val isEmergency: Boolean
    ) : RouteDecision()

    /**
     * Place an emergency call via Android cellular network (only reachable when
     * policy.forceEmergencyViaSim == true and the dialed number is an emergency number).
     * preferredSim may be null on a SIM-less phone capable of emergency-only calls.
     */
    data class PlaceEmergencyCellular(
        val preferredSim: SimLineDescriptor?,
        val number: String
    ) : RouteDecision()

    /**
     * Place a SIP call via an explicitly verified, enabled, and online SIP account.
     * When bypassTelecomForEmergency == true (user disabled forceEmergencyViaSim and dialed
     * an emergency-like PBX extension such as 112/911), the SIP engine MUST dial directly
     * without calling Android TelecomManager.placeCall(), preventing OEM ROM hijacking to cellular.
     */
    data class PlaceSipCall(
        val accountId: String,
        val accountLabel: String,
        val target: String,
        val bypassTelecomForEmergency: Boolean
    ) : RouteDecision()
}

sealed class RouteError {
    data object EmptyNumber : RouteError()
    data object NoLineSelected : RouteError()
    data class InvalidNumberForSim(val number: String) : RouteError()
    data class SimUnavailable(val requestedHandleId: String) : RouteError()
    data class SipAccountNotFound(val accountId: String) : RouteError()
    data class SipAccountDisabled(val accountLabel: String) : RouteError()
    data class SipAccountNotOnline(
        val accountLabel: String,
        val state: RegistrationState,
        val detail: String
    ) : RouteError()

    /** The dialed text cannot be turned into a valid SIP request URI. */
    data class InvalidSipTarget(
        val input: String,
        val reason: SipTarget.InvalidReason
    ) : RouteError()
}

sealed class RouteResult {
    data class Proceed(val decision: RouteDecision) : RouteResult()
    data class Rejected(val error: RouteError) : RouteResult()
}

sealed class TapSource {
    abstract val number: String
    abstract val displayName: String

    data class Recent(
        override val number: String,
        override val displayName: String,
        val lastLineId: CallLineId?
    ) : TapSource()

    data class Favorite(
        override val number: String,
        override val displayName: String,
        val pinnedLineId: CallLineId?
    ) : TapSource()

    data class Contact(
        override val number: String,
        override val displayName: String
    ) : TapSource()
}

sealed class ListTapDecision {
    data class DialWithLine(val lineId: CallLineId?) : ListTapDecision()
    data object AskUser : ListTapDecision()
}

/**
 * Fail-closed, zero-fallback call router: thin adapter over the pure, deterministic
 * [RoutingPolicyEngine] and [DialStringNormalizer] (kotlin stdlib + same-package
 * [SipTarget] only; no Android/SDK/feature dependency in the extracted policy).
 * This object maps the existing model types ([AvailableLinesSnapshot], [CallLineId],
 * [RegistrationState], [ListTapBehavior]) onto pure immutable inputs and maps pure
 * outcomes back, preserving every pre-existing public signature for other teams.
 *
 * Security & Safety Invariants:
 * 1. NEVER silently falls back from SIP to SIM, or from SIM to SIP, or from SIM1 to SIM2,
 *    or from SIP Account A to SIP Account B.
 * 2. When [RoutingPolicy.forceEmergencyViaSim] is true, emergency numbers are ALWAYS forced
 *    to cellular and NEVER sent to SIP.
 * 3. When [RoutingPolicy.forceEmergencyViaSim] is false (Local PBX mode), emergency numbers
 *    strictly follow the user's chosen line; if SIP is chosen, [RouteDecision.PlaceSipCall.bypassTelecomForEmergency]
 *    is set to true so Android Telecom cannot hijack 112/911 into a real cellular emergency call.
 * 4. Disappeared/disabled lines cause selection invalidation (null) rather than silent switching.
 */
object CallRouter {

    fun route(
        rawNumber: String,
        requestedLine: CallLineId?,
        lines: AvailableLinesSnapshot,
        policy: RoutingPolicy,
        emergencyDetector: EmergencyNumberDetector,
        isEmergencyRetry: Boolean = false
    ): RouteResult {
        val outcome = RoutingPolicyEngine.route(
            rawNumber = rawNumber,
            requestedLine = requestedLine.toRef(),
            lines = lines.toSnapshot(),
            policy = policy.toInput(isEmergencyRetry),
            isEmergencyNumber = { emergencyDetector.isEmergencyNumber(it) }
        )
        return outcome.toRouteResult(lines)
    }

    /**
     * Validates a persisted/selected line against the current available lines.
     * NEVER switches silently from a vanished line to another line.
     */
    fun validateSelectedLine(
        current: CallLineId?,
        lines: AvailableLinesSnapshot,
        hasEverSelectedLine: Boolean
    ): CallLineId? {
        val validated = RoutingPolicyEngine.validateSelectedLine(
            current = current.toRef(),
            lines = lines.toSnapshot(),
            hasEverSelectedLine = hasEverSelectedLine
        )
        return validated.toCallLineId()
    }

    /**
     * Resolves what should happen when the user taps a Recent call, Favorite, or Contact.
     * Never silently falls back to a different line when a remembered/pinned line is gone.
     */
    fun resolveListTap(
        source: TapSource,
        currentSelectedLine: CallLineId?,
        lines: AvailableLinesSnapshot,
        policy: RoutingPolicy,
        emergencyDetector: EmergencyNumberDetector
    ): ListTapDecision {
        val (kind, rememberedLine) = when (source) {
            is TapSource.Recent -> RoutingTapKind.RECENT to source.lastLineId?.toRef()
            is TapSource.Favorite -> RoutingTapKind.FAVORITE to source.pinnedLineId?.toRef()
            is TapSource.Contact -> RoutingTapKind.CONTACT to null
        }
        val outcome = RoutingPolicyEngine.resolveListTap(
            number = source.number,
            kind = kind,
            rememberedLine = rememberedLine,
            currentSelectedLine = currentSelectedLine.toRef(),
            lines = lines.toSnapshot(),
            policy = policy.toInput(),
            isEmergencyNumber = { emergencyDetector.isEmergencyNumber(it) }
        )
        return when (outcome) {
            is RoutingTapOutcome.Dial -> ListTapDecision.DialWithLine(outcome.line.toCallLineId())
            is RoutingTapOutcome.AskUser -> ListTapDecision.AskUser
        }
    }

    fun isLineSelectable(lineId: CallLineId?, lines: AvailableLinesSnapshot): Boolean =
        RoutingPolicyEngine.isLineSelectable(lineId.toRef(), lines.toSnapshot())

    fun isSipUriFormat(input: String): Boolean = DialStringNormalizer.isSipUriFormat(input)

    /**
     * Strips invisible Unicode bidi / zero-width marks (common when pasting RTL phone numbers)
     * and converts Arabic-Indic, Persian, and full-width Unicode digits to ASCII 0-9.
     */
    fun stripInvisibleBidi(input: String): String = DialStringNormalizer.stripInvisibleBidi(input)

    fun normalizeUnicodeDigits(input: String): String = DialStringNormalizer.normalizeUnicodeDigits(input)

    fun extractEmergencyCandidate(input: String): String =
        DialStringNormalizer.extractEmergencyCandidate(input)

    fun reachesEmergencyNumber(input: String, isEmergency: (String) -> Boolean): Boolean =
        DialStringNormalizer.reachesEmergencyNumber(input, isEmergency)

    fun normalizeCellularNumber(input: String): String =
        DialStringNormalizer.normalizeCellularNumber(input)

    // ------------------------------------------------------------------
    // Adapter mappings between existing model types and pure inputs.
    // ------------------------------------------------------------------

    private fun CallLineId?.toRef(): RoutingLineRef = when (this) {
        null -> RoutingLineRef.None
        is CallLineId.Sim -> RoutingLineRef.SimRef(storageKey = storageKey, handleId = handleId)
        // Parse-only: a legacy key maps to its unchanged legacy storageKey, which
        // cannot equal any current inventory `sim2:` key, so ordinary routing
        // fails closed (SimUnavailable) until a unique-only migration substitutes it.
        is CallLineId.LegacySim -> RoutingLineRef.SimRef(storageKey = storageKey, handleId = handleId)
        is CallLineId.Sip -> RoutingLineRef.SipRef(accountId = accountId)
    }

    private fun RoutingLineRef?.toCallLineId(): CallLineId? = when (this) {
        null, RoutingLineRef.None -> null
        is RoutingLineRef.SimRef -> CallLineId.fromStorageKey(storageKey)
        is RoutingLineRef.SipRef -> CallLineId.Sip(accountId)
    }

    private fun AvailableLinesSnapshot.toSnapshot(): RoutingSnapshot = RoutingSnapshot(
        sims = sims.map { SimRoutingLine(storageKey = it.id.storageKey, handleId = it.id.handleId, serviceState = it.serviceState.toRouting()) },
        sips = sips.map {
            SipRoutingLine(
                accountId = it.accountId,
                domain = it.domain,
                enabled = it.enabled,
                registrationState = it.registrationState.toRouting(),
                registrationDetail = it.registrationDetail,
                effectiveLabel = it.effectiveLabel
            )
        }
    )

    private fun SimServiceState.toRouting(): RoutingSimServiceState = when (this) {
        SimServiceState.UNKNOWN -> RoutingSimServiceState.UNKNOWN
        SimServiceState.IN_SERVICE -> RoutingSimServiceState.IN_SERVICE
        SimServiceState.OUT_OF_SERVICE -> RoutingSimServiceState.OUT_OF_SERVICE
        SimServiceState.AIRPLANE_MODE -> RoutingSimServiceState.AIRPLANE_MODE
        SimServiceState.SIM_ABSENT -> RoutingSimServiceState.SIM_ABSENT
    }

    private fun RoutingSimServiceState.toSimServiceState(): SimServiceState = when (this) {
        RoutingSimServiceState.UNKNOWN -> SimServiceState.UNKNOWN
        RoutingSimServiceState.IN_SERVICE -> SimServiceState.IN_SERVICE
        RoutingSimServiceState.OUT_OF_SERVICE -> SimServiceState.OUT_OF_SERVICE
        RoutingSimServiceState.AIRPLANE_MODE -> SimServiceState.AIRPLANE_MODE
        RoutingSimServiceState.SIM_ABSENT -> SimServiceState.SIM_ABSENT
    }

    private fun RoutingPolicy.toInput(isEmergencyRetry: Boolean = false): RoutingPolicyInput = RoutingPolicyInput(
        forceEmergencyViaSim = forceEmergencyViaSim,
        emergencyNoSimLine = emergencyNoSimLine.toRef(),
        isEmergencyRetry = isEmergencyRetry,
        listTapBehavior = listTapBehavior.toRouting()
    )

    private fun RegistrationState.toRouting(): RoutingRegistrationState = when (this) {
        RegistrationState.UNREGISTERED -> RoutingRegistrationState.UNREGISTERED
        RegistrationState.REGISTERING -> RoutingRegistrationState.REGISTERING
        RegistrationState.REGISTERED -> RoutingRegistrationState.REGISTERED
        RegistrationState.ERROR -> RoutingRegistrationState.ERROR
    }

    private fun RoutingRegistrationState.toRegistrationState(): RegistrationState = when (this) {
        RoutingRegistrationState.UNREGISTERED -> RegistrationState.UNREGISTERED
        RoutingRegistrationState.REGISTERING -> RegistrationState.REGISTERING
        RoutingRegistrationState.REGISTERED -> RegistrationState.REGISTERED
        RoutingRegistrationState.ERROR -> RegistrationState.ERROR
    }

    private fun ListTapBehavior.toRouting(): RoutingListTapBehavior = when (this) {
        ListTapBehavior.SMART_REMEMBER -> RoutingListTapBehavior.SMART_REMEMBER
        ListTapBehavior.ALWAYS_SELECTED_LINE -> RoutingListTapBehavior.ALWAYS_SELECTED_LINE
        ListTapBehavior.ALWAYS_ASK -> RoutingListTapBehavior.ALWAYS_ASK
    }

    private fun RoutingOutcome.toRouteResult(lines: AvailableLinesSnapshot): RouteResult = when (this) {
        is RoutingOutcome.Cellular -> {
            val selected = if (isEmergency) {
                lines.sims.firstOrNull { it.id.storageKey == sim.storageKey }
            } else {
                lines.sims.singleOrNull { it.id.storageKey == sim.storageKey }
            } ?: return RouteResult.Rejected(RouteError.SimUnavailable(sim.handleId))
            RouteResult.Proceed(
                RouteDecision.PlaceCellularCall(sim = selected, number = number, isEmergency = isEmergency)
            )
        }

        is RoutingOutcome.EmergencyCellular -> RouteResult.Proceed(
            RouteDecision.PlaceEmergencyCellular(
                preferredSim = preferredSim?.let { p ->
                    lines.sims.firstOrNull { it.id.storageKey == p.storageKey }
                },
                number = number
            )
        )

        is RoutingOutcome.SipCall -> RouteResult.Proceed(
            RouteDecision.PlaceSipCall(
                accountId = accountId,
                accountLabel = accountLabel,
                target = target,
                bypassTelecomForEmergency = bypassTelecomForEmergency
            )
        )

        is RoutingOutcome.Rejected -> RouteResult.Rejected(error.toRouteError())
    }

    private fun RoutingRejection.toRouteError(): RouteError = when (this) {
        RoutingRejection.EmptyNumber -> RouteError.EmptyNumber
        RoutingRejection.NoLineSelected -> RouteError.NoLineSelected
        is RoutingRejection.InvalidNumberForSim -> RouteError.InvalidNumberForSim(number)
        is RoutingRejection.SimUnavailable -> RouteError.SimUnavailable(requestedHandleId)
        is RoutingRejection.SipAccountNotFound -> RouteError.SipAccountNotFound(accountId)
        is RoutingRejection.SipAccountDisabled -> RouteError.SipAccountDisabled(accountLabel)
        is RoutingRejection.SipAccountNotOnline -> RouteError.SipAccountNotOnline(
            accountLabel = accountLabel,
            state = state.toRegistrationState(),
            detail = detail
        )
        is RoutingRejection.InvalidSipTarget -> RouteError.InvalidSipTarget(input, reason)
    }
}
