package org.evensteven.phone.data

import org.evensteven.phone.model.SimLineDescriptor

data class BoundSimLine<T>(val descriptor: SimLineDescriptor, val handle: T, val subscriptionId: Int? = null)

// A handle can be reassigned without changing its ID. Slot and display labels can move.
fun <T> BoundSimLine<T>.revalidate(read: () -> List<BoundSimLine<T>>): T? {
    val fresh = read().singleOrNull { it.descriptor.id == descriptor.id } ?: return null
    return fresh.handle.takeIf { it == handle && fresh.subscriptionId == subscriptionId }
}

enum class SimStatus { READY, EMPTY, RESTRICTED, UNAVAILABLE }

