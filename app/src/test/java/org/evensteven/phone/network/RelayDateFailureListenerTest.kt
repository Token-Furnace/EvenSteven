package org.evensteven.phone.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1274: one wrong-certificate-date event must lead to one delivery, not an endless loop. */
class RelayDateFailureListenerTest {

    private val queue = ArrayDeque<() -> Unit>()
    private val received = mutableListOf<Pair<String, Int>>()
    private val listener = relayDateFailureListener(
        post = { queue.addLast(it) },
        onFailure = { key, code -> received.add(key to code) },
        stale = { false },
    )

    /** Runs what was posted, like the main thread does. Bounded, so that a loop fails instead of hanging. */
    private fun drain(max: Int = 100) {
        repeat(max) {
            if (queue.isEmpty()) return
            queue.removeFirst().invoke()
        }
        error("queue did not empty within $max; loop")
    }

    @Test fun oneEventIsDeliveredOnceAndQueueEmpties() {
        listener.onRelaySetupDateFailure("relay:1", -2)
        drain()
        assertEquals(1, received.size)
        assertEquals("relay:1" to -2, received[0])
        assertTrue(queue.isEmpty())
    }

    @Test fun secondEventDeliveredAfterQueueDrained() {
        listener.onRelaySetupDateFailure("relay:1", -3)
        drain()
        listener.onRelaySetupDateFailure("relay:2", -2)
        drain()
        assertEquals(2, received.size)
        assertEquals("relay:2" to -2, received[1])
        assertTrue(queue.isEmpty())
    }

    @Test fun staleEventDiscardedWithoutPost() {
        val staleListener = relayDateFailureListener(
            post = { queue.addLast(it) },
            onFailure = { key, code -> received.add(key to code) },
            stale = { true },
        )
        staleListener.onRelaySetupDateFailure("relay:1", -2)
        drain()
        assertTrue(received.isEmpty())
        assertTrue(queue.isEmpty())
    }
}
