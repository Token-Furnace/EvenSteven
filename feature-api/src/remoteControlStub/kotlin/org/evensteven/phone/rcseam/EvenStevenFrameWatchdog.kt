package org.evensteven.phone.rcseam

// Play-variant stub (#remote-removal): same enum/sealed vocabulary as the lab
// core, no-op watchdog. The lab build compiles the real watchdog from
// org.evensteven.remotecontrol (see StreamSeamAliases).

/** Which renderer stream a frame observation came from. */
enum class EvenStevenFrameStream {
    /** Local preview texture cadence: frames the camera is producing ("sent"). */
    SENT,

    /** Remote video texture cadence: frames actually rendered ("shown"). */
    SHOWN,
}

/** Pure watchdog output; the Android layer maps these onto [EvenStevenEvent.Frame]. */
sealed interface EvenStevenFrameSignal {
    val stream: EvenStevenFrameStream

    data class FirstFrame(override val stream: EvenStevenFrameStream) : EvenStevenFrameSignal

    /** No texture update for >= the threshold while video is active. */
    data class NoFrame(override val stream: EvenStevenFrameStream, val sinceMs: Long) : EvenStevenFrameSignal

    /** First update after a [NoFrame] signal. */
    data class RunningAgain(override val stream: EvenStevenFrameStream) : EvenStevenFrameSignal

    /** Trailing-window fps estimate, emitted only when the rounded value changes. */
    data class Fps(override val stream: EvenStevenFrameStream, val fps: Float) : EvenStevenFrameSignal
}

/** Play-variant no-op watchdog: never observes frames, never signals. */
class EvenStevenFrameWatchdog(
    private val noFrameThresholdMs: Long = DEFAULT_NO_FRAME_MS,
    private val fpsWindowMs: Long = DEFAULT_FPS_WINDOW_MS,
) {
    fun setVideoActive(active: Boolean) {}

    val isVideoActive: Boolean get() = false

    fun onFrame(stream: EvenStevenFrameStream, nowMs: Long): List<EvenStevenFrameSignal> = emptyList()

    fun tick(nowMs: Long): List<EvenStevenFrameSignal> = emptyList()

    fun estimateFps(stream: EvenStevenFrameStream, nowMs: Long): Float? = null

    fun frameCount(stream: EvenStevenFrameStream): Long = 0L

    fun reset(stream: EvenStevenFrameStream) {}

    fun resetAll() {}

    companion object {
        const val DEFAULT_NO_FRAME_MS: Long = 2_000L
        const val DEFAULT_FPS_WINDOW_MS: Long = 1_000L
    }
}
