package org.evensteven.phone.service

import java.io.File
import org.evensteven.phone.service.captionmodel.CaptionModelInUse

/**
 * The process-wide Moonshine model (#834, Task A).
 *
 * Twin of `NemotronEngineHolder`: before this, every call built its own
 * [NativeMoonshineEngine], so a second ringing call loaded a second copy
 * of the model. Now calls lease the one shared engine; the native
 * transcriber is closed only when the last lease ends, and
 * [NativeMoonshineEngine] still waits for its decoder threads to leave
 * before freeing anything.
 *
 * The speed check and the near-side write-up keep their own short-lived
 * instances: they only run while no call is active (the busy gate in
 * `CaptionSpeeds`), so they never overlap a leased call engine.
 */
internal object MoonshineEngineHolder {

    class Lease internal constructor(
        val engine: NativeMoonshineEngine,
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

    private var engine: NativeMoonshineEngine? = null
    private var leases = 0

    @Synchronized
    fun acquire(modelDir: File, log: (String) -> Unit): Lease {
        // Counted before the engine (and its file loads) exist, so a model
        // delete from settings can never race this lease (#834 review).
        CaptionModelInUse.acquire(CaptionModelPack.MOONSHINE)
        leases++
        val current = try {
            engine ?: NativeMoonshineEngine(modelDir, log).also { engine = it }
        } catch (t: Throwable) {
            // No lease is handed out, so undo both counts here: a failed
            // construction must not block model delete for the process life.
            CaptionModelInUse.release(CaptionModelPack.MOONSHINE)
            leases--
            throw t
        }
        return Lease(current) { release(current) }
    }

    @Synchronized
    private fun release(leased: NativeMoonshineEngine) {
        CaptionModelInUse.release(CaptionModelPack.MOONSHINE)
        leases--
        if (leases <= 0) {
            leases = 0
            if (engine === leased) engine = null
            leased.requestClose()
        }
    }
}
