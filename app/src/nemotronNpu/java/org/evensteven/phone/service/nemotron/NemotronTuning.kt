package org.evensteven.phone.service.nemotron

import org.evensteven.phone.service.moonshine.MoonshineConfig

/** Numbers of the Nemotron streaming 0.6B int8 exports with the 1120 ms chunk (#834). */
object NemotronTuning {
    /** `chunk_shift` 112 frames of 10 ms, from the metadata of encoder.int8.onnx. */
    const val PASS_MS = 1_120L

    /** `window_size` 121 frames: audio a pass needs before it can start. */
    const val WINDOW_MS = 1_210L

    /** Silence that carries the last word through one pass and gives one empty pass after it. */
    const val FLUSH_MS = WINDOW_MS + PASS_MS + 100L

    const val MAX_LINE_CHARS = 240
    const val RESET_TEXT_CHARS = 4_000

    /** The two-stream bench on the Galaxy S20 FE measured load 0.42 with 4 threads, 0.44 with 2. */
    const val THREADS = 4

    /**
     * Moonshine's settings, except where the longer passes matter: the gate must
     * let [FLUSH_MS] of silence through or the last words of a sentence stay in
     * the buffer, and a probe shorter than two passes would measure nothing, so
     * a paused side would never come back.
     */
    fun config(): MoonshineConfig {
        val chunkMs = MoonshineConfig().chunkMs
        return MoonshineConfig(
            gateHangoverMs = (FLUSH_MS + chunkMs - 1) / chunkMs * chunkMs,
            probeChunks = ((WINDOW_MS + PASS_MS) / chunkMs + 1).toInt(),
        )
    }
}
