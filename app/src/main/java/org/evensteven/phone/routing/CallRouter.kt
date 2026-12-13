package org.evensteven.phone.routing

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor

/**
 * Pure interface for emergency number detection so CallRouter is 100% deterministic and unit-testable.
 */
fun interface EmergencyNumberDetector {
    fun isEmergencyNumber(normalizedNumber: String): Boolean
}

data class RoutingPolicy(
    val forceEmergencyViaSim: Boolean = true,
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
 * Fail-closed, zero-fallback call router.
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
        emergencyDetector: EmergencyNumberDetector
    ): RouteResult {
        val cleanedInput = stripInvisibleBidi(rawNumber).trim()
        if (cleanedInput.isEmpty()) {
            return RouteResult.Rejected(RouteError.EmptyNumber)
        }

        val isSipUri = isSipUriFormat(cleanedInput)
        val emergencyCandidate = extractEmergencyCandidate(cleanedInput)
        val isEmergency = emergencyCandidate.isNotEmpty() &&
            emergencyDetector.isEmergencyNumber(emergencyCandidate)

        // Rule 1: Forced emergency via cellular when safety toggle is ON
        if (isEmergency && policy.forceEmergencyViaSim) {
            if (requestedLine is CallLineId.Sim) {
                val exactSim = lines.findSim(requestedLine)
                if (exactSim != null) {
                    return RouteResult.Proceed(
                        RouteDecision.PlaceCellularCall(
                            sim = exactSim,
                            number = emergencyCandidate,
                            isEmergency = true
                        )
                    )
                }
            }
            return RouteResult.Proceed(
                RouteDecision.PlaceEmergencyCellular(
                    preferredSim = lines.sims.firstOrNull(),
                    number = emergencyCandidate
                )
            )
        }

        // Rule 2: Explicit line is mandatory (fail-closed)
        if (requestedLine == null) {
            return RouteResult.Rejected(RouteError.NoLineSelected)
        }

        return when (requestedLine) {
            is CallLineId.Sim -> routeViaSim(
                rawNumber = cleanedInput,
                isSipUri = isSipUri,
                requestedSim = requestedLine,
                lines = lines
            )

            is CallLineId.Sip -> routeViaSip(
                rawNumber = cleanedInput,
                requestedSip = requestedLine,
                lines = lines,
                isEmergencyLike = isEmergency
            )
        }
    }

    private fun routeViaSim(
        rawNumber: String,
        isSipUri: Boolean,
        requestedSim: CallLineId.Sim,
        lines: AvailableLinesSnapshot
    ): RouteResult {
        if (isSipUri) {
            return RouteResult.Rejected(RouteError.InvalidNumberForSim(rawNumber))
        }
        val exactSim = lines.findSim(requestedSim)
            ?: return RouteResult.Rejected(RouteError.SimUnavailable(requestedSim.handleId))

        // Never silently drop letters from a SIM dial string (e.g. 1-800-FLOWERS must not
        // become 1800). SIP-style input was already rejected above.
        val normalizedForSim = normalizeUnicodeDigits(rawNumber).trim()
            .removePrefix("tel:").removePrefix("TEL:")
        if (normalizedForSim.any { it.isLetter() }) {
            return RouteResult.Rejected(RouteError.InvalidNumberForSim(rawNumber))
        }

        val dialable = normalizeCellularNumber(rawNumber)
        if (dialable.isEmpty()) {
            return RouteResult.Rejected(RouteError.EmptyNumber)
        }

        return RouteResult.Proceed(
            RouteDecision.PlaceCellularCall(
                sim = exactSim,
                number = dialable,
                isEmergency = false
            )
        )
    }

    private fun routeViaSip(
        rawNumber: String,
        requestedSip: CallLineId.Sip,
        lines: AvailableLinesSnapshot,
        isEmergencyLike: Boolean
    ): RouteResult {
        val exactSip = lines.findSip(requestedSip)
            ?: return RouteResult.Rejected(RouteError.SipAccountNotFound(requestedSip.accountId))

        if (!exactSip.enabled) {
            return RouteResult.Rejected(RouteError.SipAccountDisabled(exactSip.effectiveLabel))
        }

        if (exactSip.registrationState != RegistrationState.REGISTERED) {
            return RouteResult.Rejected(
                RouteError.SipAccountNotOnline(
                    accountLabel = exactSip.effectiveLabel,
                    state = exactSip.registrationState,
                    detail = exactSip.registrationDetail
                )
            )
        }

        // Canonicalize here (authoritative): "doug" -> sip:doug@<account domain>,
        // "alice@acme.com" -> sip:alice@acme.com, sip:/sips: preserved.
        val resolved = SipTarget.resolve(rawNumber, exactSip.domain)
        if (resolved is SipTarget.Result.Invalid) {
            return RouteResult.Rejected(
                RouteError.InvalidSipTarget(rawNumber, resolved.reason)
            )
        }
        val target = (resolved as SipTarget.Result.Resolved).uri

        return RouteResult.Proceed(
            RouteDecision.PlaceSipCall(
                accountId = exactSip.accountId,
                accountLabel = exactSip.effectiveLabel,
                target = target,
                bypassTelecomForEmergency = isEmergencyLike
            )
        )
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
        if (current != null) {
            return if (isLineSelectable(current, lines)) current else null
        }
        if (hasEverSelectedLine) {
            // User previously had a line and it vanished — require explicit re-selection.
            return null
        }
        // Very first launch with no prior selection: auto-select ONLY if there is unambiguously 1 line.
        val allSelectable: List<CallLineId> = lines.sims.map { it.id } + lines.enabledSips.map { it.id }
        return if (allSelectable.size == 1) allSelectable.first() else null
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
        val candidate = extractEmergencyCandidate(source.number.trim())
        if (policy.forceEmergencyViaSim && candidate.isNotEmpty() && emergencyDetector.isEmergencyNumber(candidate)) {
            val validSim = if (currentSelectedLine is CallLineId.Sim && isLineSelectable(currentSelectedLine, lines)) {
                currentSelectedLine
            } else {
                null
            }
            return ListTapDecision.DialWithLine(validSim)
        }

        // An explicit per-favorite pinned line always takes precedence over generic list-tap policies
        // (including ALWAYS_ASK), while still failing closed to AskUser if that exact pinned line is gone.
        if (source is TapSource.Favorite && source.pinnedLineId != null) {
            return if (isLineSelectable(source.pinnedLineId, lines)) {
                ListTapDecision.DialWithLine(source.pinnedLineId)
            } else {
                ListTapDecision.AskUser
            }
        }

        return when (policy.listTapBehavior) {
            ListTapBehavior.ALWAYS_ASK -> ListTapDecision.AskUser

            ListTapBehavior.ALWAYS_SELECTED_LINE -> {
                if (currentSelectedLine != null && isLineSelectable(currentSelectedLine, lines)) {
                    ListTapDecision.DialWithLine(currentSelectedLine)
                } else {
                    ListTapDecision.AskUser
                }
            }

            ListTapBehavior.SMART_REMEMBER -> {
                when (source) {
                    is TapSource.Favorite -> {
                        val target = source.pinnedLineId ?: currentSelectedLine
                        if (target != null && isLineSelectable(target, lines)) {
                            ListTapDecision.DialWithLine(target)
                        } else {
                            ListTapDecision.AskUser
                        }
                    }

                    is TapSource.Recent -> {
                        val target = source.lastLineId ?: currentSelectedLine
                        if (target != null && isLineSelectable(target, lines)) {
                            ListTapDecision.DialWithLine(target)
                        } else {
                            ListTapDecision.AskUser
                        }
                    }

                    is TapSource.Contact -> {
                        if (currentSelectedLine != null && isLineSelectable(currentSelectedLine, lines)) {
                            ListTapDecision.DialWithLine(currentSelectedLine)
                        } else {
                            ListTapDecision.AskUser
                        }
                    }
                }
            }
        }
    }

    fun isLineSelectable(lineId: CallLineId?, lines: AvailableLinesSnapshot): Boolean = when (lineId) {
        is CallLineId.Sim -> lines.findSim(lineId) != null
        is CallLineId.Sip -> lines.findSip(lineId)?.enabled == true
        null -> false
    }

    fun isSipUriFormat(input: String): Boolean {
        val lower = input.trim().lowercase()
        return lower.startsWith("sip:") || lower.startsWith("sips:") || lower.contains('@')
    }

    /**
     * Strips invisible Unicode bidi / zero-width marks (common when pasting RTL phone numbers)
     * and converts Arabic-Indic, Persian, and full-width Unicode digits to ASCII 0-9.
     */
    fun stripInvisibleBidi(input: String): String = buildString(input.length) {
        for (ch in input) {
            val isInvisibleBidi = ch in '\u200B'..'\u200F' ||
                ch in '\u202A'..'\u202E' ||
                ch in '\u2066'..'\u2069' ||
                ch == '\uFEFF' ||
                ch == '\u061C'
            if (!isInvisibleBidi) append(ch)
        }
    }

    fun normalizeUnicodeDigits(input: String): String = buildString(input.length) {
        for (ch in stripInvisibleBidi(input)) {
            if (ch.isDigit() && ch !in '0'..'9') {
                val value = Character.getNumericValue(ch)
                if (value in 0..9) append(('0'.code + value).toChar())
            } else {
                append(ch)
            }
        }
    }

    fun extractEmergencyCandidate(input: String): String {
        val asciiDigits = normalizeUnicodeDigits(input).trim()
        val strippedUri = asciiDigits
            .removePrefix("tel:")
            .removePrefix("TEL:")
            .removePrefix("sip:")
            .removePrefix("SIP:")
            .removePrefix("sips:")
            .removePrefix("SIPS:")
            .substringBefore('@')
            .substringBefore(';')
        return strippedUri.filter { it in '0'..'9' || it == '+' || it == '*' || it == '#' }
    }

    fun normalizeCellularNumber(input: String): String {
        val asciiDigits = normalizeUnicodeDigits(input).trim()
        val stripped = asciiDigits.removePrefix("tel:").removePrefix("TEL:")
        return stripped.filter { it in '0'..'9' || it == '+' || it == '*' || it == '#' || it == ',' || it == ';' }
    }
}
