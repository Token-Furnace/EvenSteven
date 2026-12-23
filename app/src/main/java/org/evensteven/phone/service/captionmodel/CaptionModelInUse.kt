package org.evensteven.phone.service.captionmodel

import org.evensteven.phone.service.CaptionModelPack

/**
 * Which caption model packs a live engine currently leases (#834 review).
 *
 * The engine holders live in the flavour source sets (Moonshine/Nemotron
 * full builds only); this process-wide count lives in main so the settings
 * provisioner can refuse to delete model files under a running call. The
 * sherpa/Moonshine loaders memory-map the ONNX files, so unlinking them
 * mid-call can crash native decoding or lose captions for that call.
 *
 * [acquire]/[release] and the delete guard share one lock: a lease taken
 * after the delete check must not race the unlink, so [guardedDelete]
 * holds the lock across check and delete, and holders count their lease
 * under the same lock before they touch the files.
 */
object CaptionModelInUse {

    private val lock = Any()
    private val counts = IntArray(CaptionModelPack.entries.size)

    fun acquire(pack: CaptionModelPack) {
        if (pack == CaptionModelPack.NONE) return
        synchronized(lock) { counts[pack.ordinal]++ }
    }

    fun release(pack: CaptionModelPack) {
        if (pack == CaptionModelPack.NONE) return
        synchronized(lock) {
            if (counts[pack.ordinal] > 0) counts[pack.ordinal]--
        }
    }

    fun isInUse(pack: CaptionModelPack): Boolean {
        if (pack == CaptionModelPack.NONE) return false
        return synchronized(lock) { counts[pack.ordinal] > 0 }
    }

    /**
     * Runs [delete] only while no lease on [pack] is held, atomically
     * against [acquire]. Returns false (and does nothing) when in use.
     */
    fun guardedDelete(pack: CaptionModelPack, delete: () -> Unit): Boolean {
        if (pack == CaptionModelPack.NONE) return false
        return synchronized(lock) {
            if (counts[pack.ordinal] > 0) {
                false
            } else {
                delete()
                true
            }
        }
    }
}
