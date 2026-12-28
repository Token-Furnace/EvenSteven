package org.evensteven.phone.service.npucaption

import java.util.concurrent.atomic.AtomicBoolean

/**
 * One transcriber's hold on [NpuCaptionInUse] (#834): acquire once from
 * bind to stop, release exactly once however the call ends - failure,
 * give-up, stop, or a dead `:npu` binder. Idempotent both ways, so
 * racing end paths (stop during a probe, give-up during a retry)
 * cannot double-release another call's lease or leak this one.
 * Pure JVM: the lease actions are injected for tests.
 */
class NpuCaptionLeaseGuard(
    private val packId: String,
    private val acquireLease: (String) -> Unit = { NpuCaptionInUse.acquire(it) },
    private val releaseLease: (String) -> Unit = { NpuCaptionInUse.release(it) },
) {
    private val held = AtomicBoolean(false)

    val isHeld: Boolean get() = held.get()

    /** Takes the lease when not held; false when already held or [mayAcquire] refuses. */
    fun acquireOnce(mayAcquire: () -> Boolean = { true }): Boolean {
        if (!mayAcquire()) return false
        if (!held.compareAndSet(false, true)) return false
        acquireLease(packId)
        return true
    }

    /** Releases exactly once; calling it when not held changes nothing. */
    fun releaseOnce(): Boolean {
        if (!held.compareAndSet(true, false)) return false
        releaseLease(packId)
        return true
    }
}
