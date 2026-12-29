package org.evensteven.phone.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * #834 latch lifetime: a binder death (or close) must release ALL handshake
 * latches, so a handshake blocked in any await wakes immediately and fails on
 * its result checks instead of burning the probe deadline.
 *
 * Plain JVM test: HandshakeLatches is pure Kotlin (no Android/Binder types),
 * which is why it is extracted into its own file. The test source set is only
 * wired for builds that compile the classes under test.
 */
class NpuSessionHandshakeTest {

    /** #1471: an ordinary call, without captions, ends the wait for a recorded file at once. */
    @Test
    fun aCallStopsTheWaitForAFile() {
        val call = AtomicBoolean(false)
        val asked = CountDownLatch(2)
        val stopped = AtomicReference<Boolean>()
        val waiter = Thread {
            stopped.set(stoppedBefore(CountDownLatch(1), 10_000) { asked.countDown(); call.get() })
        }.apply { start() }
        assertTrue(asked.await(2, TimeUnit.SECONDS))
        call.set(true)
        waiter.join(1_000)
        assertFalse("the wait ends within a second", waiter.isAlive)
        assertTrue(stopped.get())
        assertFalse("an answer first", stoppedBefore(CountDownLatch(0), 10_000) { false })
        assertFalse("no answer in time", stoppedBefore(CountDownLatch(1), 50) { false })
    }

    @Test
    fun releaseAllDuringOpenWaitFailsPromptlyWithFalseResult() {
        val latches = HandshakeLatches()
        val deadlineMs = 10_000L
        // Stands in for NpuSession.openedOk: only a MSG_OPENED reply can set
        // it, and a dead binder never sends one.
        val openedOk = AtomicBoolean(false)
        val outcome = AtomicReference<Boolean>()
        val enteredAwait = CountDownLatch(1)

        val waiter = Thread({
            enteredAwait.countDown()
            // Mirrors the opened stage of NpuSession.handshake(): a false await
            // or a false openedOk both fail the handshake.
            outcome.set(
                latches.opened.await(deadlineMs, TimeUnit.MILLISECONDS) && openedOk.get(),
            )
        }, "handshake-open-test").apply { start() }

        assertTrue("waiter entered the OPEN await", enteredAwait.await(2, TimeUnit.SECONDS))
        val releaseStart = System.nanoTime()
        latches.releaseAll()

        waiter.join(2_000)
        assertFalse("waiter must wake on releaseAll, not wait out the 10 s deadline", waiter.isAlive)
        assertFalse("handshake must fail after the binder death", outcome.get())
        val elapsedMs = (System.nanoTime() - releaseStart) / 1_000_000L
        assertTrue("release must land well under the 10 s deadline (${elapsedMs} ms)", elapsedMs < 2_000L)
    }

    @Test
    fun releaseAllReleasesAllFourLatches() {
        val latches = HandshakeLatches()
        val results = arrayOfNulls<Boolean>(4)
        val threads = listOf(
            Thread { results[0] = latches.connected.await(5, TimeUnit.SECONDS) },
            Thread { results[1] = latches.version.await(5, TimeUnit.SECONDS) },
            Thread { results[2] = latches.canRun.await(5, TimeUnit.SECONDS) },
            Thread { results[3] = latches.opened.await(5, TimeUnit.SECONDS) },
        )
        threads.forEach { it.start() }
        Thread.sleep(50)
        latches.releaseAll()
        threads.forEach { it.join(2_000) }
        assertTrue("all latch waiters must wake", threads.all { !it.isAlive })
        assertTrue("all four latches must be released", results.all { it == true })
    }

    @Test
    fun releaseAllReleasesTheHardwareLatchToo() {
        val latches = HandshakeLatches()
        val waiter = Thread {
            runCatching { latches.hardware.await(5, TimeUnit.SECONDS) }
        }.apply { start() }
        Thread.sleep(50)
        latches.releaseAll()
        waiter.join(2_000)
        assertFalse("hardware latch waiter must wake on releaseAll", waiter.isAlive)
    }

    @Test
    fun normalOpenSuccessStillPasses() {
        val latches = HandshakeLatches()
        val openedOk = AtomicBoolean(true)
        val outcome = AtomicReference<Boolean>()
        val waiter = Thread({
            outcome.set(
                latches.opened.await(5, TimeUnit.SECONDS) && openedOk.get(),
            )
        }, "handshake-open-success-test").apply { start() }
        // A late MSG_OPENED reply must not be disturbed by the extraction.
        latches.opened.countDown()
        waiter.join(2_000)
        assertFalse("waiter must finish", waiter.isAlive)
        assertTrue("normal handshake still succeeds", outcome.get())
    }
}
