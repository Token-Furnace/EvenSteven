package org.evensteven.phone.service

/**
 * #1249mic3c: the sound-count watch's per-sample decision as pure production
 * logic (executable host-side). Interruptions — hold/pending-hold/mute, null
 * stats — reset to a fresh baseline with zero advances, so an inherited delta
 * across an interruption can never promote PROVEN without two consecutive
 * rising samples observed after it. A decrease re-baselines without counting;
 * equality breaks the run.
 */
internal data class ReopenSampleState(
    val s0p: Long = -1L,
    val s0b: Long = -1L,
    val advancing: Int = 0
)

internal data class ReopenSampleOutcome(
    val state: ReopenSampleState,
    val promoted: Boolean,
    val countedRise: Boolean
)

internal object ReopenSoundCount {

    const val ADVANCE_TICKS = 2

    fun observe(
        state: ReopenSampleState,
        interrupted: Boolean,
        packetsSent: Long?,
        bytesSent: Long?,
        ticks: Int = ADVANCE_TICKS
    ): ReopenSampleOutcome {
        if (interrupted || packetsSent == null || bytesSent == null) {
            // interruption or unusable stats: fresh baseline, zero advances
            return ReopenSampleOutcome(ReopenSampleState(), promoted = false, countedRise = false)
        }
        var s0p = state.s0p
        var s0b = state.s0b
        var advancing = state.advancing
        var countedRise = false
        if (s0p < 0L) {
            s0p = packetsSent
            s0b = bytesSent
        } else if (packetsSent < s0p || bytesSent < s0b) {
            s0p = packetsSent
            s0b = bytesSent
            advancing = 0
        } else if (packetsSent > s0p && bytesSent > s0b) {
            s0p = packetsSent
            s0b = bytesSent
            advancing++
            countedRise = true
        } else {
            s0p = packetsSent
            s0b = bytesSent
            advancing = 0
        }
        val promoted = countedRise && advancing >= ticks
        return ReopenSampleOutcome(ReopenSampleState(s0p, s0b, advancing), promoted, countedRise)
    }
}
