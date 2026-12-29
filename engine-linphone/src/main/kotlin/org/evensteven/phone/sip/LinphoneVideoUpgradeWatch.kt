package org.evensteven.phone.sip

/**
 * Bounded wait for the peer's video after our mid-call upgrade re-INVITE.
 *
 * The SDP answer alone is not proof: a PBX can answer with video on before the
 * far end decides. The upgrade lands when a video packet arrives or a frame is
 * decoded; it fails after [graceTicks] ticks of a running call with neither.
 * Ticks while the call is not running (still updating, held) do not count.
 *
 * Pure JVM so the timeline is unit-testable; the engine does the scheduling.
 */
internal class LinphoneVideoUpgradeWatch(private val graceTicks: Int = GRACE_TICKS) {

    enum class Verdict { NONE, WAIT, LANDED, FAILED }

    private class Attempt(val baselinePackets: Long) {
        var ticks = 0
        var decoded = false
    }

    private val attempts = HashMap<String, Attempt>()

    fun start(key: String, baselinePackets: Long) {
        attempts[key] = Attempt(baselinePackets)
    }

    fun isWatching(key: String): Boolean = key in attempts

    fun onFrameDecoded(key: String) {
        attempts[key]?.decoded = true
    }

    /** [Verdict.LANDED] and [Verdict.FAILED] are returned once, then [Verdict.NONE]. */
    fun tick(key: String, packetsReceived: Long, running: Boolean): Verdict {
        val attempt = attempts[key] ?: return Verdict.NONE
        val verdict = when {
            attempt.decoded || packetsReceived > attempt.baselinePackets -> Verdict.LANDED
            running && ++attempt.ticks >= graceTicks -> Verdict.FAILED
            else -> Verdict.WAIT
        }
        if (verdict != Verdict.WAIT) attempts.remove(key)
        return verdict
    }

    fun cancel(key: String) {
        attempts.remove(key)
    }

    companion object {
        const val TICK_MS = 1_000L
        /** #595: a person may still be answering; ~30 s, not 13 s. */
        const val GRACE_TICKS = 30
        /** #595 B side: the accepting side has already been asked; ~10 s. */
        const val ACCEPT_GRACE_TICKS = 10
    }
}
