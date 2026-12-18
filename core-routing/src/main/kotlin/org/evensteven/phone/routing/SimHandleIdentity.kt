package org.evensteven.phone.routing

import org.evensteven.phone.model.CallLineId

/**
 * Pure full-identity match result for an explicitly requested SIM handle.
 * [Exact] is the only outcome that may proceed to placement.
 */
sealed interface ExplicitSimMatch {
    data class Exact(val sim: CallLineId.Sim) : ExplicitSimMatch
    data object Missing : ExplicitSimMatch
    data object Ambiguous : ExplicitSimMatch
    data object WrongProfile : ExplicitSimMatch
}

/**
 * Matches an explicit SIM identity against the current candidate inventory
 * on the FULL quadruple (package, class, handleId, userId); never a
 * first-match fallback and independent of enumeration order.
 *
 * Pure JVM (#14): in :core-routing, depends only on :core-model types;
 * Android `PhoneAccountHandle` conversion stays in the app adapter.
 *
 * - exactly one full-equal candidate -> [ExplicitSimMatch.Exact]
 * - more than one full-equal candidate -> [ExplicitSimMatch.Ambiguous]
 * - no full-equal candidate, but a candidate shares class+id (so it differs
 *   in package and/or user) -> [ExplicitSimMatch.WrongProfile]
 * - otherwise -> [ExplicitSimMatch.Missing]
 */
fun matchExplicit(
    explicit: CallLineId.Sim,
    candidates: List<CallLineId.Sim>
): ExplicitSimMatch {
    val exact = candidates.filter { it == explicit }
    return when {
        exact.size == 1 -> ExplicitSimMatch.Exact(exact.single())
        exact.size > 1 -> ExplicitSimMatch.Ambiguous
        candidates.any {
            it.componentClassName == explicit.componentClassName && it.handleId == explicit.handleId
        } -> ExplicitSimMatch.WrongProfile
        else -> ExplicitSimMatch.Missing
    }
}
