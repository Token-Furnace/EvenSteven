package org.evensteven.phone.service

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PendingSipOutgoingTest {
    private var now = 123L
    private val pending = PendingSipOutgoing { now }
    private val chosen = SipDialRequest("sips:alice@example.org", "work", "Alice", true)

    @Test fun onlyOriginalRequestCanSupplyTheLineAndTarget() {
        val id = requireNotNull(pending.register(chosen))
        assertNull(pending.take(""))
        assertNull(pending.take("foreign"))
        assertNull(pending.register(chosen.copy(accountId = "other")))
        assertSame(chosen, pending.take(id))
        assertNull(pending.take(id))
        assertFalse(pending.isBusy())
    }

    @Test fun processRestartCannotReconstructADialFromExtras() {
        val id = requireNotNull(pending.register(chosen))
        assertNull(PendingSipOutgoing { now }.take(id))
    }

    @Test fun expiredCallbackCannotTakeAReplacementRequest() {
        val old = requireNotNull(pending.register(chosen))
        now += 10_001
        assertNull(pending.take(old))
        val next = requireNotNull(pending.register(chosen))
        assertNull(pending.take(old))
        now += 10_000
        assertSame(chosen, pending.take(next))
    }

    @Test fun creationRejectionAndImmediateFallbackHaveOneWinner() {
        val id = requireNotNull(pending.register(chosen))
        val gate = CyclicBarrier(3)
        val pool = Executors.newFixedThreadPool(3)
        try {
            val callbacks = List(3) {
                pool.submit<SipDialRequest?> {
                    gate.await(5, TimeUnit.SECONDS)
                    pending.take(id)
                }
            }
            assertEquals(listOf(chosen), callbacks.mapNotNull { it.get(10, TimeUnit.SECONDS) })
        } finally {
            pool.shutdownNow()
        }
    }
}
