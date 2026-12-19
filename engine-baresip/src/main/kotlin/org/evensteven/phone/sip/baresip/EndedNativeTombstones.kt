package org.evensteven.phone.sip.baresip

/**
 * Bounded tombstone of ended native incarnations (#55 follow-up): the engine
 * must keep suppressing late deliveries for ended calls, but an unbounded set
 * grows with every call on a long-lived engine. FIFO cap evicts the eldest
 * ended incarnation first; a recycled native id younger than the cap is still
 * suppressed, which is the window the late deliveries actually arrive in.
 */
internal class EndedNativeTombstones(private val cap: Int) {
    private val order = LinkedHashSet<Pair<String, Long>>()

    operator fun plusAssign(pair: Pair<String, Long>) {
        if (!order.add(pair)) return
        while (order.size > cap) {
            val eldest = order.iterator().next()
            order.remove(eldest)
        }
    }

    operator fun minusAssign(pair: Pair<String, Long>) {
        order.remove(pair)
    }

    operator fun contains(pair: Pair<String, Long>): Boolean = pair in order

    fun size(): Int = order.size
}
