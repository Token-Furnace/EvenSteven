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

/**
 * All active bindings must be readable (usable subscription id + home country)
 * before the map is reduced to distinct countries. Any incomplete binding
 * (null/negative subscription id or a null/blank home country) cancels the
 * whole map and returns null: fail-closed, so any unreadable country cancels
 * the lookup instead of being silently dropped. Ambiguous/retired duplicate
 * subscription ids still reduce out as before.
 */
fun <T> List<BoundSimLine<T>>.subscriptionCountries(): Map<Int, String>? =
    if (isEmpty()) emptyMap()
    else run {
        // Validate every active binding first: an unreadable or incomplete
        // binding cancels the whole country map (fail-closed).
        for (binding in this) {
            val id = binding.subscriptionId
            val iso = binding.descriptor?.homeCountry
            if (id == null || id < 0 || iso.isNullOrBlank()) return@run null
        }
        // Reduce unambiguous bindings to distinct countries.
        groupBy { it.subscriptionId }.mapNotNull { (id, matches) ->
            val iso = matches.singleOrNull()?.descriptor?.homeCountry
            if (id == null || id < 0 || iso.isNullOrBlank()) null else id to iso.trim().uppercase(java.util.Locale.ROOT)
        }.toMap()
    }

/**
 * Known per-subscription countries from usable bindings only. Partial is
 * intentional: SMS/history region resolution keeps working for surviving
 * lines even when overall coverage is incomplete. Lookup must use
 * [subscriptionCountries] (or the inventory's complete-only map) instead.
 */
fun <T> List<BoundSimLine<T>>.knownSubscriptionCountries(): Map<Int, String> =
    mapNotNull { binding ->
        val id = binding.subscriptionId
        val iso = binding.descriptor.homeCountry?.trim()?.uppercase(java.util.Locale.ROOT)
        if (id == null || id < 0 || iso.isNullOrBlank()) null else id to iso
    }.distinctBy { it.first }.toMap()

// A handle can be reassigned without changing its ID. Slot and display labels can move.
fun <T> BoundSimLine<T>.revalidate(read: () -> List<BoundSimLine<T>>): T? {
    val fresh = read().singleOrNull { it.descriptor.id == descriptor.id } ?: return null
    return fresh.handle.takeIf { it == handle && fresh.subscriptionId == subscriptionId }
}

enum class SimStatus { READY, EMPTY, RESTRICTED, UNAVAILABLE }

