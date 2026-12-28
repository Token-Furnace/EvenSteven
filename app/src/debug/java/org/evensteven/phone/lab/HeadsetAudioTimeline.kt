package org.evensteven.phone.lab

import org.json.JSONObject

/**
 * Pure model for #1460 stage 1: headset audio state observed during a call,
 * with two separate anchors:
 *  - [HeadsetCallTracker.requestNanos] = the real Bluetooth route request,
 *  - [HeadsetCallTracker.answerNanos] = the real call answer (not the first
 *    headset broadcast).
 *
 * A state event never creates either anchor. Per-event deltas are reported
 * separately and are UNKNOWN (null) when the anchor is unavailable or the
 * event predates it. A request never implies CONNECTED; CONNECTING is not
 * CONNECTED; a duplicate CONNECTED is not a new connection or loss; one
 * connected episode ends in one loss; LOST stays LOST through the rest of a
 * disconnect sequence. Missing permission is UNKNOWN, never guessed.
 */
internal enum class HeadsetAudioState {
    UNKNOWN,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
    DISCONNECTED,
    LOST,
}

internal data class HeadsetAudioEvent(
    val call: String,
    val state: HeadsetAudioState,
    val previous: HeadsetAudioState?,
    val requestNanos: Long?,
    val answerNanos: Long?,
    val atNanos: Long,
    val lossCount: Int,
    val permissionGranted: Boolean,
    val duplicate: Boolean = false,
    val reason: String? = null,
) {
    /** Monotonic ms since the real route request; null when unavailable or before it. */
    val sinceRequestMs: Double? get() = requestNanos?.let {
        if (it <= atNanos) HeadsetAudio.millis(it, atNanos) else null
    }
    /** Monotonic ms since the real call answer; null before the answer or when unknown. */
    val sinceAnswerMs: Double? get() = answerNanos?.let {
        if (it <= atNanos) HeadsetAudio.millis(it, atNanos) else null
    }
}

internal class HeadsetCallTracker(
    val call: String,
    private val timeoutNanos: Long = 10_000L * 1_000_000L,
) {
    @Volatile var requestNanos: Long? = null
    @Volatile var answerNanos: Long? = null
    @Volatile var permissionGranted: Boolean = true
    @Volatile var state: HeadsetAudioState = HeadsetAudioState.UNKNOWN
    @Volatile var lossCount: Int = 0
    @Volatile var everConnected: Boolean = false
    @Volatile var duplicateConnections: Int = 0
    @Volatile var finished: Boolean = false
    @Volatile var reason: String? = null

    private val lock = Any()

    /** The real Bluetooth route request; a request alone is not a connection. */
    fun request(atNanos: Long) {
        synchronized(lock) {
            if (finished) return
            if (requestNanos == null) requestNanos = atNanos
        }
    }

    /** The real call answer; set by the call-state hook, never by a headset event. */
    fun answer(atNanos: Long) {
        synchronized(lock) {
            if (finished) return
            if (answerNanos == null) answerNanos = atNanos
        }
    }

    fun onState(raw: HeadsetAudioState, atNanos: Long): HeadsetAudioEvent? {
        synchronized(lock) {
            if (finished) return null
            if (!permissionGranted) {
                state = HeadsetAudioState.UNKNOWN
                reason = "PERMISSION"
                finished = true
                return null
            }
            val previous = state
            val next: HeadsetAudioState
            val duplicate: Boolean
            when (raw) {
                HeadsetAudioState.CONNECTING -> {
                    next = HeadsetAudioState.CONNECTING
                    duplicate = false
                }
                HeadsetAudioState.CONNECTED -> if (state == HeadsetAudioState.CONNECTED) {
                    next = HeadsetAudioState.CONNECTED
                    duplicate = true
                    duplicateConnections++
                } else {
                    next = HeadsetAudioState.CONNECTED
                    duplicate = false
                    everConnected = true
                }
                HeadsetAudioState.DISCONNECTING,
                HeadsetAudioState.DISCONNECTED,
                HeadsetAudioState.LOST -> {
                    if (state == HeadsetAudioState.LOST) {
                        // Already lost: the rest of the disconnect sequence
                        // stays LOST and adds no second loss.
                        next = HeadsetAudioState.LOST
                        duplicate = false
                    } else if (everConnected) {
                        next = HeadsetAudioState.LOST
                        duplicate = false
                        lossCount++
                        everConnected = false
                    } else {
                        // Never connected: a disconnect is not a loss we saw.
                        next = HeadsetAudioState.DISCONNECTED
                        duplicate = false
                    }
                }
                HeadsetAudioState.UNKNOWN -> {
                    next = HeadsetAudioState.UNKNOWN
                    duplicate = false
                }
            }
            state = next
            return HeadsetAudioEvent(
                call = call,
                state = next,
                previous = previous,
                requestNanos = requestNanos,
                answerNanos = answerNanos,
                atNanos = atNanos,
                lossCount = lossCount,
                permissionGranted = true,
                duplicate = duplicate,
            )
        }
    }

    /** A request with no answer/state by the deadline is UNKNOWN, not connected. */
    fun expire(atNanos: Long): HeadsetAudioEvent? {
        synchronized(lock) {
            if (finished) return null
            if (!permissionGranted) {
                finished = true
                reason = "PERMISSION"
                state = HeadsetAudioState.UNKNOWN
                return HeadsetAudioEvent(
                    call, HeadsetAudioState.UNKNOWN, null, requestNanos, answerNanos, atNanos,
                    lossCount, false, reason = reason,
                )
            }
            if (requestNanos == null && answerNanos == null) return null
            val anchor = requestNanos ?: answerNanos ?: return null
            if (atNanos - anchor < timeoutNanos) return null
            if (answerNanos == null && requestNanos != null) {
                // A request with no call answer and no state answer is unknown.
                finished = true
                reason = "TIMEOUT"
                state = HeadsetAudioState.UNKNOWN
                return HeadsetAudioEvent(
                    call, HeadsetAudioState.UNKNOWN, null, requestNanos, answerNanos, atNanos,
                    lossCount, true, reason = reason,
                )
            }
            return null
        }
    }

    fun finish(reason: String) {
        synchronized(lock) {
            if (finished) return
            finished = true
            this.reason = reason
            if (state == HeadsetAudioState.UNKNOWN && answerNanos == null) {
                // No answer observed: the observation is incomplete, not connected.
            }
        }
    }
}

/** One observation per real call; safe for the broadcast thread and the poll thread. */
internal class HeadsetAudioTracker(
    private val timeoutNanos: Long = 10_000L * 1_000_000L,
) {
    private val lock = Any()
    private val calls = LinkedHashMap<String, HeadsetCallTracker>()

    fun start(call: String, permissionGranted: Boolean = true): HeadsetCallTracker {
        synchronized(lock) {
            calls[call]?.let { return it }
            val tracker = HeadsetCallTracker(call, timeoutNanos).apply {
                this.permissionGranted = permissionGranted
            }
            calls[call] = tracker
            return tracker
        }
    }

    fun request(call: String, atNanos: Long) {
        synchronized(lock) { calls[call]?.request(atNanos) }
    }

    fun answer(call: String, atNanos: Long) {
        synchronized(lock) { calls[call]?.answer(atNanos) }
    }

    fun onState(call: String, raw: HeadsetAudioState, atNanos: Long): HeadsetAudioEvent? =
        synchronized(lock) { calls[call]?.onState(raw, atNanos) }

    fun expire(call: String, atNanos: Long): HeadsetAudioEvent? =
        synchronized(lock) { calls[call]?.expire(atNanos) }

    fun finish(call: String, reason: String) {
        synchronized(lock) { calls[call]?.finish(reason) }
    }

    fun remove(call: String) {
        synchronized(lock) { calls.remove(call) }
    }

    fun snapshot(call: String): HeadsetCallTracker? = synchronized(lock) { calls[call] }
}

internal object HeadsetAudio {
    // Real android-35 values (javap -constants on platforms/android-35/android.jar):
    // BluetoothHeadset.STATE_AUDIO_DISCONNECTED=10, STATE_AUDIO_CONNECTING=11,
    // STATE_AUDIO_CONNECTED=12 arrive as ACTION_AUDIO_STATE_CHANGED's EXTRA_STATE
    // (= BluetoothProfile.EXTRA_STATE). BluetoothProfile.STATE_* 0-3 are
    // connection states of ACTION_CONNECTION_STATE_CHANGED, never audio states.
    const val HEADSET_DISCONNECTED = 10
    const val HEADSET_CONNECTING = 11
    const val HEADSET_CONNECTED = 12

    // AudioManager.SCO_AUDIO_STATE_DISCONNECTED=0, SCO_AUDIO_STATE_CONNECTED=1,
    // SCO_AUDIO_STATE_CONNECTING=2, SCO_AUDIO_STATE_ERROR=-1 arrive as
    // ACTION_SCO_AUDIO_STATE_UPDATED's EXTRA_SCO_AUDIO_STATE. Note CONNECTED=1
    // and CONNECTING=2: an SCO error means the audio channel is lost.
    const val SCO_DISCONNECTED = 0
    const val SCO_CONNECTED = 1
    const val SCO_CONNECTING = 2
    const val SCO_ERROR = -1

    fun fromHeadsetState(value: Int): HeadsetAudioState = when (value) {
        HEADSET_CONNECTING -> HeadsetAudioState.CONNECTING
        HEADSET_CONNECTED -> HeadsetAudioState.CONNECTED
        HEADSET_DISCONNECTED -> HeadsetAudioState.DISCONNECTED
        else -> HeadsetAudioState.UNKNOWN
    }

    fun fromScoState(value: Int): HeadsetAudioState = when (value) {
        SCO_CONNECTING -> HeadsetAudioState.CONNECTING
        SCO_CONNECTED -> HeadsetAudioState.CONNECTED
        SCO_DISCONNECTED -> HeadsetAudioState.DISCONNECTED
        SCO_ERROR -> HeadsetAudioState.LOST
        else -> HeadsetAudioState.UNKNOWN
    }

    fun millis(fromNanos: Long, toNanos: Long): Double = (toNanos - fromNanos) / 100_000 / 10.0
}

/** Pure JSON; the caller passes an opaque call token. No address, name or number. */
internal object HeadsetAudioJson {
    fun control(
        event: String,
        call: String,
        nanos: Long,
        permissionGranted: Boolean,
        state: String? = null,
        reason: String? = null,
        lossCount: Int = 0,
    ): String = JSONObject().apply {
        put("event", event)
        put("call", call)
        put("monotonic_ms", HeadsetAudio.millis(0L, nanos))
        put("permission", permissionGranted)
        put("state", state ?: JSONObject.NULL)
        put("loss_count", lossCount)
        put("reason", reason ?: JSONObject.NULL)
    }.toString()

    fun event(event: HeadsetAudioEvent, source: String): String = JSONObject().apply {
        put("event", "headset_audio")
        put("call", event.call)
        put("state", event.state.name)
        put("previous", event.previous?.name ?: JSONObject.NULL)
        put("source", source)
        put("route_request_ms", event.requestNanos?.let { HeadsetAudio.millis(0L, it) } ?: JSONObject.NULL)
        put("call_answer_ms", event.answerNanos?.let { HeadsetAudio.millis(0L, it) } ?: JSONObject.NULL)
        put("event_ms", HeadsetAudio.millis(0L, event.atNanos))
        put("since_request_ms", event.sinceRequestMs ?: JSONObject.NULL)
        put("since_answer_ms", event.sinceAnswerMs ?: JSONObject.NULL)
        put("loss_count", event.lossCount)
        put("permission", event.permissionGranted)
        put("duplicate", event.duplicate)
        put("reason", event.reason ?: JSONObject.NULL)
    }.toString()
}