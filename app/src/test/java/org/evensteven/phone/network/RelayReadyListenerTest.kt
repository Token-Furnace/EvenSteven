package org.evensteven.phone.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1256: one relay-ready event must lead to one call, not to an endless loop. */
class RelayReadyListenerTest {

    private val queue = ArrayDeque<() -> Unit>()
    private val received = mutableListOf<String>()
    private val listener = relayReadyListener({ queue.addLast(it) }, { received.add(it) })

    /** Runs what was posted, like the main thread does. Bounded, so that a loop fails instead of hanging. */
    private fun drain() {
        var turns = 0
        while (queue.isNotEmpty() && turns++ < 100) queue.removeFirst().invoke()
    }

    @Test
    fun oneEventIsPostedAndDeliveredOnce() {
        listener.onRelayReady("relay-1")
        assertTrue("must not be delivered on the calling thread", received.isEmpty())

        drain()

        assertEquals(listOf("relay-1"), received)
        assertTrue("the event must not post itself again", queue.isEmpty())
    }

    @Test
    fun everyEventIsDeliveredInOrder() {
        listener.onRelayReady("relay-1")
        listener.onRelayReady("relay-2")

        drain()

        assertEquals(listOf("relay-1", "relay-2"), received)
    }
}
