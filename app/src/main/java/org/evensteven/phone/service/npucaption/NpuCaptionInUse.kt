package org.evensteven.phone.service.npucaption

/**
 * Which NPU caption pack a live call currently leases (#834). The engine
 * holders call [acquire] while a call uses the model and [release] when it
 * stops; the settings block and the downloader refuse to delete or unpack
 * under a lease. The NPU loaders memory-map the model files, so unlinking them
 * mid-call can crash native decoding or lose captions for that call.
 *
 * [guardedDelete] holds the lock across check and delete so a lease taken
 * after the delete check cannot race the unlink.
 */
object NpuCaptionInUse {

    private val lock = Any()
    private val counts = HashMap<String, Int>()
    /**
     * One action per pack, run (outside [lock]) when that pack's lease count drops to zero.
     * Kept across releases so a removal that could not happen yet is retried on the next release.
     */
    private val onLastRelease = HashMap<String, () -> Unit>()

    fun acquire(packId: String) {
        synchronized(lock) { counts[packId] = (counts[packId] ?: 0) + 1 }
    }

    fun release(packId: String) {
        var run: (() -> Unit)? = null
        synchronized(lock) {
            val current = counts[packId] ?: return
            if (current > 0) {
                counts[packId] = current - 1
                if (counts[packId] == 0) run = onLastRelease[packId]
            }
        }
        // Never delete while holding this lock: the removal may call back into guardedDelete.
        run?.invoke()
    }

    fun isInUse(packId: String): Boolean = synchronized(lock) { (counts[packId] ?: 0) > 0 }

    /**
     * Registers [action] to run when [packId]'s lease count drops to zero, outside this lock.
     * Use [NpuModelProvisioner.completePendingRemoval] for a removal remembered by [discard].
     */
    fun watchLastRelease(packId: String, action: () -> Unit) {
        synchronized(lock) { onLastRelease[packId] = action }
    }

    /**
     * Runs [delete] only while no lease on [packId] is held, atomically
     * against [acquire]. Returns false (and does nothing) when in use.
     */
    fun guardedDelete(packId: String, delete: () -> Unit): Boolean =
        synchronized(lock) {
            if ((counts[packId] ?: 0) > 0) {
                false
            } else {
                delete()
                true
            }
        }
}
