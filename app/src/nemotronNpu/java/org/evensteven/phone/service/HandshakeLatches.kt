package org.evensteven.phone.service

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The handshake latches of [NpuSession], extracted as pure Kotlin so the
 * latch lifetime can be unit-tested on the JVM (no Robolectric/Binder needed).
 *
 * A binder death or [NpuSession.close] must release ALL of them: a handshake
 * parked in any await (version, canRun, opened) then wakes and fails on its
 * result checks (versionResult/canRunResult/openedOk stay at their initial
 * values) instead of blocking until the probe deadline. Releasing only
 * [connected] was the bug where a death mid-handshake still blocked.
 *
 * It lives in the NPU source set, which engine-free and F-Droid builds do
 * not compile, same as [NpuSession].
 */
internal class HandshakeLatches {
    private val connectedLatch = CountDownLatch(1)
    private val versionLatch = CountDownLatch(1)
    private val canRunLatch = CountDownLatch(1)
    private val openedLatch = CountDownLatch(1)
    private val hardwareLatch = CountDownLatch(1)
    private val fileLatch = CountDownLatch(1)

    val connected: CountDownLatch get() = connectedLatch
    val version: CountDownLatch get() = versionLatch
    val canRun: CountDownLatch get() = canRunLatch
    val opened: CountDownLatch get() = openedLatch
    val hardware: CountDownLatch get() = hardwareLatch
    val file: CountDownLatch get() = fileLatch

    /** Releases every latch so all blocked handshakes wake and fail. */
    fun releaseAll() {
        connectedLatch.countDown()
        versionLatch.countDown()
        canRunLatch.countDown()
        openedLatch.countDown()
        hardwareLatch.countDown()
        fileLatch.countDown()
    }
}

/** True when [stop] says so before [latch] opens; false when it opens first or after [waitMs]. */
internal fun stoppedBefore(latch: CountDownLatch, waitMs: Long, stop: () -> Boolean): Boolean {
    val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
    while (true) {
        if (stop()) return true
        val left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime())
        if (left <= 0) return false
        try {
            if (latch.await(minOf(left, STOP_CHECK_MS), TimeUnit.MILLISECONDS)) return false
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
    }
}

private const val STOP_CHECK_MS = 200L
