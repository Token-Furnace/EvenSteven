package org.evensteven.phone.service.moonshine

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Drain-time energy / silence gate (DESIGN-B 7, belt and braces).
 *
 * Placement is the drain side of the backend input queue: silence still
 * advances the queue (timestamps and order preserved) and is only consumed
 * without being fed to the decoder. A closed gate therefore makes silent
 * input structurally unable to produce text (the Whisper-on-zeros
 * hallucination class) and silence cannot keep the decoder busy.
 *
 * dBFS is referenced to 32768 (a full-scale square wave reads 0 dBFS; a
 * full-scale sine reads -3 dBFS). Thresholds are ASSUMPTIONS from
 * DESIGN-B 7 (open >= -45, close <= -50, 300 ms hangover) and are calibrated
 * on device. Between the thresholds the state is unchanged (hysteresis).
 *
 * Not thread-safe: one instance per leg, used only on that leg's decoder
 * thread.
 */
class EnergyGate(private val config: MoonshineConfig = MoonshineConfig()) {

    private var open = false
    private var hangoverChunksLeft = 0
    private val hangoverChunks: Int = (config.gateHangoverMs / config.chunkMs).toInt()

    /** Feeds one chunk; returns true when the chunk should reach the decoder. */
    fun isOpen(pcm16: ShortArray): Boolean {
        val dbfs = rmsDbfs(pcm16)
        if (dbfs >= config.gateOpenDbfs) {
            open = true
            hangoverChunksLeft = hangoverChunks
        } else if (dbfs <= config.gateCloseDbfs) {
            if (hangoverChunksLeft > 0) hangoverChunksLeft-- else open = false
        }
        // Hysteresis band: state (and hangover) unchanged.
        return open
    }

    fun reset() {
        open = false
        hangoverChunksLeft = 0
    }

    companion object {
        /**
         * RMS of 16-bit PCM in dBFS referenced to 32768. An all-zero chunk is
         * -inf (floored as a very negative number by the epsilon).
         */
        fun rmsDbfs(pcm16: ShortArray): Double {
            if (pcm16.isEmpty()) return Double.NEGATIVE_INFINITY
            var sum = 0.0
            for (s in pcm16) sum += s.toDouble() * s
            val rms = sqrt(sum / pcm16.size)
            return 20.0 * log10(rms / 32768.0 + 1e-12)
        }
    }
}
