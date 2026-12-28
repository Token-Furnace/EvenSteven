package org.evensteven.phone.data

import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.UnifiedCallRecord

data class BoundSimLine<T>(val descriptor: SimLineDescriptor, val handle: T, val subscriptionId: Int? = null)

/** The archived call owns its line. A missing binding cannot fall back to another SIM. */
fun UnifiedCallRecord.homeCountryOn(lines: List<SimLineDescriptor>): String? {
    if (transportType != CallTransportType.CELLULAR || lineId == null) return null
    return lines.singleOrNull { it.id == lineId }?.homeCountry
}

/** A missing, ambiguous or retired subscription never borrows another SIM's country. */
fun <T> List<BoundSimLine<T>>.subscriptionCountries(): Map<Int, String> =
    groupBy { it.subscriptionId }.mapNotNull { (id, matches) ->
        val iso = matches.singleOrNull()?.descriptor?.homeCountry
        if (id == null || id < 0 || iso == null) null else id to iso
    }.toMap()

// A handle can be reassigned without changing its ID. Slot and display labels can move.
fun <T> BoundSimLine<T>.revalidate(read: () -> List<BoundSimLine<T>>): T? {
    val fresh = read().singleOrNull { it.descriptor.id == descriptor.id } ?: return null
    return fresh.handle.takeIf { it == handle && fresh.subscriptionId == subscriptionId }
}

enum class SimStatus { READY, EMPTY, RESTRICTED, UNAVAILABLE }

