package org.evensteven.phone.routing

sealed interface RoutingOutcome {
    data class Cellular(val sim: SimRoutingLine, val number: String, val isEmergency: Boolean) : RoutingOutcome
    data class EmergencyCellular(val preferredSim: SimRoutingLine?, val number: String) : RoutingOutcome
    data class SipCall(
        val accountId: String,
        val accountLabel: String,
        val target: String,
        val bypassTelecomForEmergency: Boolean
    ) : RoutingOutcome

    data class Rejected(val error: RoutingRejection) : RoutingOutcome
}

sealed interface RoutingRejection {
    data object EmptyNumber : RoutingRejection
    data object NoLineSelected : RoutingRejection
    data class InvalidNumberForSim(val number: String) : RoutingRejection
    data class SimUnavailable(val requestedHandleId: String) : RoutingRejection
    data class SipAccountNotFound(val accountId: String) : RoutingRejection
    data class SipAccountDisabled(val accountLabel: String) : RoutingRejection
    data class SipAccountNotOnline(
        val accountLabel: String,
        val state: RoutingRegistrationState,
        val detail: String
    ) : RoutingRejection

    data class InvalidSipTarget(val input: String, val reason: SipTarget.InvalidReason) : RoutingRejection
}

sealed interface RoutingTapOutcome {
    data class Dial(val line: RoutingLineRef?) : RoutingTapOutcome
    data object AskUser : RoutingTapOutcome
}

/**
 * Pure routing policy extracted from CallRouter.route/routeViaSim/routeViaSip/
 * validateSelectedLine/resolveListTap/isLineSelectable. Fail-closed, zero fallback:
 * never silently switches lines.
 */
object RoutingPolicyEngine {

    fun route(
        rawNumber: String,
        requestedLine: RoutingLineRef,
        lines: RoutingSnapshot,
        policy: RoutingPolicyInput,
        isEmergencyNumber: (String) -> Boolean
    ): RoutingOutcome {
        val cleaned = DialStringNormalizer.stripInvisibleBidi(rawNumber).trim()
        if (cleaned.isEmpty()) {
            return RoutingOutcome.Rejected(RoutingRejection.EmptyNumber)
        }

        val isSipUri = DialStringNormalizer.isSipUriFormat(cleaned)
        val emergencyCandidate = DialStringNormalizer.extractEmergencyCandidate(cleaned)
        val isEmergency = emergencyCandidate.isNotEmpty() && isEmergencyNumber(emergencyCandidate)

        // Rule 0 applies only to the first attempt. The single retry is bound
        // to its own explicit choice, even if the inventory changed meanwhile.
        val picked = when {
            !isEmergency -> null
            policy.isEmergencyRetry -> requestedLine
            !lines.hasUsableCellular -> policy.emergencyNoSimLine?.takeUnless { it == RoutingLineRef.None }
            else -> null
        }
        if (picked != null) {
            return when (picked) {
                is RoutingLineRef.SipRef -> routeViaSip(cleaned, picked, lines, isEmergencyLike = true)
                is RoutingLineRef.SimRef -> {
                    val exact = lines.findSim(picked.storageKey)
                    // No normal service does not rule out emergency access.
                    // Let Android decide, but only for this exact, present line.
                    if (exact == null || exact.serviceState == RoutingSimServiceState.SIM_ABSENT ||
                        exact.serviceState == RoutingSimServiceState.AIRPLANE_MODE
                    ) {
                        RoutingOutcome.Rejected(RoutingRejection.SimUnavailable(picked.handleId))
                    } else RoutingOutcome.Cellular(sim = exact, number = emergencyCandidate, isEmergency = true)
                }
                RoutingLineRef.None -> RoutingOutcome.Rejected(RoutingRejection.NoLineSelected)
            }
        }

        // Rule 1: Forced emergency via cellular when safety toggle is ON.
        // Unknown requested SIM still yields EmergencyCellular with first SIM preferred.
        if (policy.forceEmergencyViaSim && isEmergency) {
            if (requestedLine is RoutingLineRef.SimRef) {
                val exactSim = lines.emergencySim(requestedLine.storageKey)
                if (exactSim != null) {
                    return RoutingOutcome.Cellular(
                        sim = exactSim,
                        number = emergencyCandidate,
                        isEmergency = true
                    )
                }
            }
            return RoutingOutcome.EmergencyCellular(
                preferredSim = lines.sims.firstOrNull(),
                number = emergencyCandidate
            )
        }

        // Rule 2: Explicit line is mandatory (fail-closed)
        if (requestedLine is RoutingLineRef.None) {
            return RoutingOutcome.Rejected(RoutingRejection.NoLineSelected)
        }

        return when (requestedLine) {
            is RoutingLineRef.SimRef -> routeViaSim(
                cleaned = cleaned,
                isSipUri = isSipUri,
                requestedSim = requestedLine,
                lines = lines
            )

            is RoutingLineRef.SipRef -> routeViaSip(
                cleaned = cleaned,
                requestedSip = requestedLine,
                lines = lines,
                isEmergencyLike = isEmergency
            )

            is RoutingLineRef.None -> RoutingOutcome.Rejected(RoutingRejection.NoLineSelected)
        }
    }

    private fun routeViaSim(
        cleaned: String,
        isSipUri: Boolean,
        requestedSim: RoutingLineRef.SimRef,
        lines: RoutingSnapshot
    ): RoutingOutcome {
        if (isSipUri) {
            return RoutingOutcome.Rejected(RoutingRejection.InvalidNumberForSim(cleaned))
        }
        val exactSim = lines.findSim(requestedSim.storageKey)
            ?: return RoutingOutcome.Rejected(RoutingRejection.SimUnavailable(requestedSim.handleId))

        // Never silently drop letters from a SIM dial string (e.g. 1-800-FLOWERS must not
        // become 1800). SIP-style input was already rejected above.
        val normalizedForSim = DialStringNormalizer.normalizeUnicodeDigits(cleaned).trim()
            .removePrefix("tel:").removePrefix("TEL:")
        if (normalizedForSim.any { it.isLetter() }) {
            return RoutingOutcome.Rejected(RoutingRejection.InvalidNumberForSim(cleaned))
        }

        val dialable = DialStringNormalizer.normalizeCellularNumber(cleaned)
        if (dialable.isEmpty()) {
            return RoutingOutcome.Rejected(RoutingRejection.EmptyNumber)
        }

        return RoutingOutcome.Cellular(
            sim = exactSim,
            number = dialable,
            isEmergency = false
        )
    }

    private fun routeViaSip(
        cleaned: String,
        requestedSip: RoutingLineRef.SipRef,
        lines: RoutingSnapshot,
        isEmergencyLike: Boolean
    ): RoutingOutcome {
        val exactSip = lines.findSip(requestedSip.accountId)
            ?: return RoutingOutcome.Rejected(RoutingRejection.SipAccountNotFound(requestedSip.accountId))

        if (!exactSip.enabled) {
            return RoutingOutcome.Rejected(RoutingRejection.SipAccountDisabled(exactSip.effectiveLabel))
        }

        if (exactSip.registrationState != RoutingRegistrationState.REGISTERED) {
            return RoutingOutcome.Rejected(
                RoutingRejection.SipAccountNotOnline(
                    accountLabel = exactSip.effectiveLabel,
                    state = exactSip.registrationState,
                    detail = exactSip.registrationDetail
                )
            )
        }

        val resolved = SipTarget.resolve(cleaned, exactSip.domain)
        if (resolved is SipTarget.Result.Invalid) {
            return RoutingOutcome.Rejected(
                RoutingRejection.InvalidSipTarget(cleaned, resolved.reason)
            )
        }
        val target = (resolved as SipTarget.Result.Resolved).uri

        return RoutingOutcome.SipCall(
            accountId = exactSip.accountId,
            accountLabel = exactSip.effectiveLabel,
            target = target,
            bypassTelecomForEmergency = isEmergencyLike
        )
    }

    /**
     * Validates a persisted/selected line against the current available lines.
     * NEVER switches silently from a vanished line to another line.
     */
    fun validateSelectedLine(
        current: RoutingLineRef,
        lines: RoutingSnapshot,
        hasEverSelectedLine: Boolean
    ): RoutingLineRef {
        if (current !is RoutingLineRef.None) {
            return if (isLineSelectable(current, lines)) current else RoutingLineRef.None
        }
        if (hasEverSelectedLine) {
            // User previously had a line and it vanished — require explicit re-selection.
            return RoutingLineRef.None
        }
        // Very first launch with no prior selection: auto-select ONLY if there is unambiguously 1 line.
        val allSelectable: List<RoutingLineRef> =
            lines.sims.map { RoutingLineRef.SimRef(it.storageKey, it.handleId) } +
                lines.enabledSips.map { RoutingLineRef.SipRef(it.accountId) }
        // A disabled duplicate can still share the candidate's account ID.
        return allSelectable.singleOrNull()?.takeIf { isLineSelectable(it, lines) } ?: RoutingLineRef.None
    }

    fun isLineSelectable(line: RoutingLineRef, lines: RoutingSnapshot): Boolean = when (line) {
        is RoutingLineRef.SimRef -> lines.findSim(line.storageKey) != null
        is RoutingLineRef.SipRef -> lines.findSip(line.accountId)?.enabled == true
        is RoutingLineRef.None -> false
    }

    /**
     * Resolves what should happen when the user taps a Recent call, Favorite, or Contact.
     * Never silently falls back to a different line when a remembered/pinned line is gone.
     */
    fun resolveListTap(
        number: String,
        kind: RoutingTapKind,
        rememberedLine: RoutingLineRef?,
        currentSelectedLine: RoutingLineRef,
        lines: RoutingSnapshot,
        policy: RoutingPolicyInput,
        isEmergencyNumber: (String) -> Boolean
    ): RoutingTapOutcome {
        val candidate = DialStringNormalizer.extractEmergencyCandidate(number.trim())
        if (policy.forceEmergencyViaSim && candidate.isNotEmpty() && isEmergencyNumber(candidate)) {
            val validSim: RoutingLineRef? =
                if (currentSelectedLine is RoutingLineRef.SimRef &&
                    lines.emergencySim(currentSelectedLine.storageKey) != null
                ) {
                    currentSelectedLine
                } else {
                    null
                }
            return RoutingTapOutcome.Dial(validSim)
        }

        // An explicit per-favorite pinned line always takes precedence over generic list-tap policies
        // (including ALWAYS_ASK), while still failing closed to AskUser if that exact pinned line is gone.
        if (kind == RoutingTapKind.FAVORITE && rememberedLine != null) {
            return if (isLineSelectable(rememberedLine, lines)) {
                RoutingTapOutcome.Dial(rememberedLine)
            } else {
                RoutingTapOutcome.AskUser
            }
        }

        return when (policy.listTapBehavior) {
            RoutingListTapBehavior.ALWAYS_ASK -> RoutingTapOutcome.AskUser

            RoutingListTapBehavior.ALWAYS_SELECTED_LINE -> {
                if (isLineSelectable(currentSelectedLine, lines)) {
                    RoutingTapOutcome.Dial(currentSelectedLine)
                } else {
                    RoutingTapOutcome.AskUser
                }
            }

            RoutingListTapBehavior.SMART_REMEMBER -> {
                val target: RoutingLineRef = when (kind) {
                    RoutingTapKind.FAVORITE, RoutingTapKind.RECENT ->
                        rememberedLine ?: currentSelectedLine

                    RoutingTapKind.CONTACT -> currentSelectedLine
                }
                if (isLineSelectable(target, lines)) {
                    RoutingTapOutcome.Dial(target)
                } else {
                    RoutingTapOutcome.AskUser
                }
            }
        }
    }
}
