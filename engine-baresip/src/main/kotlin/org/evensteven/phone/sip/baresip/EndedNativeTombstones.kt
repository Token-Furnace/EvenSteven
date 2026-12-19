package org.evensteven.phone.sip.baresip

/**
 * Bounded FIFO set for engine incarnation bookkeeping (#55): the engine
 * must remember ended/seen native incarnations to suppress late
 * deliveries and disambiguate recycled ids, but an unbounded set grows
 * with every call on a long-lived engine (shim ids are minted unique per
 * call). FIFO cap evicts the eldest entry first; entries younger than
 * the cap are still remembered, which is the window late deliveries and
 * id reuse actually arrive in. Generic over the element type so the
 * ended-tombstone set and the seen-id set share one discipline.
 */
internal class EndedNativeTombstones<T>(private val cap: Int) {
    private val order = LinkedHashSet<T>()

    operator fun plusAssign(element: T) {
        if (!order.add(element)) return
        while (order.size > cap) {
            val eldest = order.iterator().next()
            order.remove(eldest)
        }
    }

    operator fun minusAssign(element: T) {
        order.remove(element)
    }

    operator fun contains(element: T): Boolean = element in order

    fun size(): Int = order.size
}
