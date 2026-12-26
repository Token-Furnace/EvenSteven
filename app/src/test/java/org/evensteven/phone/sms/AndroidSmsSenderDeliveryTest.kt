package org.evensteven.phone.sms

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.evensteven.smsprovider.OutgoingSmsPartId
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression for review HOLD #564: a DELIVERED broadcast racing close()
 * must not throw RejectedExecutionException on the main thread.
 */
class AndroidSmsSenderDeliveryTest {

    private val partId = OutgoingSmsPartId("msg-1", 0)

    @Test
    fun submitAfterShutdownDropsQuietly() {
        val executor = Executors.newSingleThreadExecutor()
        executor.shutdown()
        val called = AtomicBoolean(false)

        // Must not throw.
        submitDeliveredCallback(executor, partId) { called.set(true) }

        assertFalse(called.get())
    }

    @Test
    fun liveExecutorRunsCallbackOffCallingThread() {
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "sms-delivered-callback").apply { isDaemon = true }
        }
        val latch = CountDownLatch(1)
        val caller = Thread.currentThread()
        val ranOffCaller = AtomicBoolean(false)
        try {
            submitDeliveredCallback(executor, partId) { id ->
                if (id == partId && Thread.currentThread() !== caller) {
                    ranOffCaller.set(true)
                }
                latch.countDown()
            }
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            assertTrue(ranOffCaller.get())
        } finally {
            executor.shutdown()
        }
    }
}
