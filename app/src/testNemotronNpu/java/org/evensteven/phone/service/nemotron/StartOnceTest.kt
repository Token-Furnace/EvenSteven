package org.evensteven.phone.service.nemotron

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** #834: the slower of two parallel starts must not close the session that works. */
class StartOnceTest {

    @Test
    fun twoParallelStarts_oneStarts_noneCountsAsFailed() {
        val bothPassedTheFirstCheck = CyclicBarrier(2)
        val lock = Any()
        var core: Any? = null
        val started = AtomicInteger()
        val failed = AtomicInteger()
        val threads = List(2) {
            thread {
                val won = startOnce(
                    running = { synchronized(lock) { core != null } },
                    start = {
                        // Both threads are past the first check here: the race of the call.
                        bothPassedTheFirstCheck.await(10, TimeUnit.SECONDS)
                        synchronized(lock) {
                            if (core != null) {
                                false
                            } else {
                                core = Any()
                                true
                            }
                        }
                    },
                    onFailed = { failed.incrementAndGet() },
                )
                if (won) started.incrementAndGet()
            }
        }
        threads.forEach { it.join(20_000) }
        assertEquals(1, started.get())
        assertEquals(0, failed.get())
    }

    @Test
    fun aStartThatFailsWithNothingRunningIsAFailure() {
        var failed = 0
        assertFalse(startOnce(running = { false }, start = { false }, onFailed = { failed++ }))
        assertEquals(1, failed)
    }

    @Test
    fun aStartWhileRunningDoesNothing() {
        assertFalse(startOnce(running = { true }, start = { error("must not start") }, onFailed = { error("no failure") }))
    }
}
