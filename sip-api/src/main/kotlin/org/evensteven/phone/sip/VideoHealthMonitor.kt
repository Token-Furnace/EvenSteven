package org.evensteven.phone.sip

import org.evensteven.phone.model.VideoFlow
import org.evensteven.phone.model.VideoStreamStats

/**
 * Measures how long the decoder makes us wait for the next picture (#819).
 *
 * The SDK has no frame counter, but it can say "the next frame was decoded"
 * once per request. The engine asks again and again: [onRequested], then
 * [onDecoded] when the answer comes. A long wait is a frozen picture, also when
 * the screen keeps redrawing the last one.
 *
 * What counts as a freeze follows `freezeCount` in the W3C document
 * "Identifiers for WebRTC's Statistics API": a wait longer than
 * max(3 x average, average + 150 ms) over the last 30 frames. We ask only about
 * four times a second and the answer comes through the main thread, so nothing
 * under [MIN_FREEZE_MS] is counted. Times are the measured wait, which can miss
 * up to one request interval at the start of a freeze: never too long, at most
 * a little short.
 */
class VideoFrameProbe {
    private val waits = ArrayDeque<Long>()
    private var requestedAtMs: Long? = null
    private var decoded = 0L
    private var freezes = 0
    private var frozenMs = 0L
    private var longestMs = 0L

    /** Asking again while an answer is still due keeps the first time. */
    fun onRequested(nowMs: Long) {
        if (requestedAtMs == null) requestedAtMs = nowMs
    }

    fun onDecoded(nowMs: Long) {
        val since = requestedAtMs ?: return
        requestedAtMs = null
        val wait = (nowMs - since).coerceAtLeast(0L)
        if (isFreeze(wait)) {
            freezes++
            frozenMs += wait
            longestMs = maxOf(longestMs, wait)
        }
        decoded++
        waits.addLast(wait)
        if (waits.size > AVERAGE_OVER) waits.removeFirst()
    }

    /** No picture is expected now (hold, screen closed, video off): the open wait does not count. */
    fun pause() {
        requestedAtMs = null
        waits.clear()
    }

    /** Totals so far, including a freeze that has not ended yet. */
    fun flow(nowMs: Long): VideoFlow {
        val waiting = requestedAtMs?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L
        val open = if (isFreeze(waiting)) waiting else 0L
        return VideoFlow(
            framesSeen = decoded,
            waitingMs = waiting,
            freezeCount = freezes + if (open > 0L) 1 else 0,
            frozenMs = frozenMs + open,
            longestFreezeMs = maxOf(longestMs, open),
        )
    }

    private fun isFreeze(waitMs: Long): Boolean {
        if (waits.size < MIN_SAMPLES) return false
        val average = waits.average()
        return waitMs >= MIN_FREEZE_MS && waitMs > maxOf(3 * average, average + 150)
    }

    companion object {
        /** Pause between an answer and the next request. */
        const val REQUEST_INTERVAL_MS = 200L
        const val MIN_FREEZE_MS = 500L
        private const val MIN_SAMPLES = 5
        private const val AVERAGE_OVER = 30
    }
}

/**
 * What one look at the shown picture says. Only these three figures leave the
 * measurement; the pixels are never kept, logged or stored.
 */
data class PictureFacts(
    /** Average brightness, 0 to 255. */
    val brightness: Int,
    val black: Boolean,
    /** Equal for two equal pictures. The picture cannot be rebuilt from it. */
    val fingerprint: Int,
) {
    companion object {
        /**
         * [argb] is a tiny copy of the picture. Black is the rule of FFmpeg's
         * blackdetect: 98 % of the points at 10 % brightness or less. A dark
         * room or a covered camera is black too.
         */
        fun of(argb: IntArray): PictureFacts? {
            if (argb.isEmpty()) return null
            var sum = 0L
            var bright = 0
            for (c in argb) {
                // BT.601 luma.
                val luma = (299 * (c shr 16 and 0xFF) + 587 * (c shr 8 and 0xFF) + 114 * (c and 0xFF)) / 1000
                sum += luma
                if (luma > BLACK_LEVEL) bright++
            }
            return PictureFacts((sum / argb.size).toInt(), bright * 100 <= argb.size * 2, argb.contentHashCode())
        }

        private const val BLACK_LEVEL = 25
    }
}

enum class VideoHealthState {
    /** No picture from the other side is expected. */
    NOT_EXPECTED,
    /** Expected, but it is too early to say anything. */
    STARTING,
    MOVING,
    /** Nothing was ever decoded. */
    NO_PICTURE,
    /** Pictures came before, but no new one is decoded. */
    FROZEN,
    /** New pictures are decoded and all are black. */
    BLACK,
    /**
     * New pictures are decoded but the screen shows the same one: a still
     * scene, or drawing is stuck. A fact for diagnosis, not a fault by itself.
     */
    UNCHANGED,
    /** The engine cannot say whether pictures are decoded. */
    UNSUPPORTED,
}

/** Why no new picture appears. */
enum class VideoStallCause { NONE, NO_PACKETS, NOT_DECODED }

/** Turns once-a-second samples into one state (#819). Pure; the caller supplies the clock. */
class VideoHealthMonitor {
    var state = VideoHealthState.NOT_EXPECTED
        private set
    var cause = VideoStallCause.NONE
        private set

    private var expectedSinceMs: Long? = null
    private var framesAtStart = 0L
    private var lastPackets: Long? = null
    private var packetsAtMs = 0L
    private var blackSinceMs: Long? = null
    private var fingerprint: Int? = null
    private var sameSinceMs = 0L

    /** [picture] is null when the picture was not looked at this time. Returns true when the state changed. */
    fun onSample(nowMs: Long, expected: Boolean, stats: VideoStreamStats?, picture: PictureFacts?): Boolean {
        val before = state to cause
        if (!expected) {
            reset()
            return before != state to cause
        }
        val flow = stats?.flow
        if (expectedSinceMs == null) {
            expectedSinceMs = nowMs
            framesAtStart = flow?.framesSeen ?: 0L
            packetsAtMs = nowMs
        }
        if (stats != null && stats.packetsReceived != lastPackets) {
            lastPackets = stats.packetsReceived
            packetsAtMs = nowMs
        }

        val since = nowMs - (expectedSinceMs ?: nowMs)
        val seen = flow != null && flow.framesSeen > framesAtStart
        // Before the first decoded frame the view is black because it is empty.
        if (picture != null && seen) onPicture(nowMs, picture)
        state = when {
            flow == null -> VideoHealthState.UNSUPPORTED
            !seen -> if (since >= NO_PICTURE_AFTER_MS) VideoHealthState.NO_PICTURE else VideoHealthState.STARTING
            flow.waitingMs >= FROZEN_AFTER_MS -> VideoHealthState.FROZEN
            blackSinceMs?.let { nowMs - it >= BLACK_AFTER_MS } == true -> VideoHealthState.BLACK
            fingerprint != null && nowMs - sameSinceMs >= UNCHANGED_AFTER_MS -> VideoHealthState.UNCHANGED
            else -> VideoHealthState.MOVING
        }
        cause = when (state) {
            VideoHealthState.FROZEN, VideoHealthState.NO_PICTURE ->
                if (nowMs - packetsAtMs >= NO_PACKETS_AFTER_MS) VideoStallCause.NO_PACKETS
                else VideoStallCause.NOT_DECODED
            else -> VideoStallCause.NONE
        }
        return before != state to cause
    }

    private fun onPicture(nowMs: Long, picture: PictureFacts) {
        blackSinceMs = if (picture.black) blackSinceMs ?: nowMs else null
        if (picture.fingerprint != fingerprint) {
            fingerprint = picture.fingerprint
            sameSinceMs = nowMs
        }
    }

    fun reset() {
        state = VideoHealthState.NOT_EXPECTED
        cause = VideoStallCause.NONE
        expectedSinceMs = null
        lastPackets = null
        blackSinceMs = null
        fingerprint = null
    }

    /** One log line. Figures and fixed words only. */
    fun render(): String = "sip_video_health state=${state.name.lowercase()} cause=${cause.name.lowercase()}"

    companion object {
        const val NO_PICTURE_AFTER_MS = 5_000L
        const val FROZEN_AFTER_MS = 2_000L
        const val BLACK_AFTER_MS = 2_000L
        const val UNCHANGED_AFTER_MS = 10_000L
        private const val NO_PACKETS_AFTER_MS = 2_000L
    }
}
