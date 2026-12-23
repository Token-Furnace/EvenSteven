package org.evensteven.phone.service

import org.evensteven.phone.service.captionmodel.CaptionModelInUse
import org.evensteven.phone.service.nemotron.NemotronModelFiles

/**
 * The process-wide Nemotron model (#834, Task A).
 *
 * Before this, every call built its own [NemotronEngine], so a second
 * ringing call loaded a second copy of the 658 MB encoder next to the
 * first. Now calls (and the speed check) lease the one shared engine: the
 * model loads once, each lease holder opens its own streams on it, and the
 * recognizer is released only when the last lease ends. [NemotronEngine]
 * additionally waits for its decoding count to reach zero, so a hung
 * decode thread delays the release instead of racing it.
 *
 * A lease ends the engine when the count reaches zero even if a hung
 * decode thread is still counted: the next acquire then builds a fresh
 * engine while the hung one is left to process end by its counted
 * [NemotronEngine.decodingEnded], never a use-after-free.
 */
internal object NemotronEngineHolder {

    class Lease internal constructor(
        val engine: NemotronEngine,
        private val release: () -> Unit,
    ) {
        private var released = false

        @Synchronized
        fun close() {
            if (released) return
            released = true
            release()
        }
    }

    private var engine: NemotronEngine? = null
    private var leases = 0

    @Synchronized
    fun acquire(files: NemotronModelFiles, log: (String) -> Unit): Lease {
        // Counted before the engine (and its file loads) exist, so a model
        // delete from settings can never race this lease (#834 review).
        CaptionModelInUse.acquire(CaptionModelPack.NEMOTRON)
        leases++
        val current = try {
            engine ?: NemotronEngine(files, log).also { engine = it }
        } catch (t: Throwable) {
            // No lease is handed out, so undo both counts here: a failed
            // construction must not block model delete for the process life.
            CaptionModelInUse.release(CaptionModelPack.NEMOTRON)
            leases--
            throw t
        }
        return Lease(current) { release(current) }
    }

    @Synchronized
    private fun release(leased: NemotronEngine) {
        CaptionModelInUse.release(CaptionModelPack.NEMOTRON)
        leases--
        if (leases <= 0) {
            leases = 0
            if (engine === leased) engine = null
            leased.requestClose()
        }
    }
}
