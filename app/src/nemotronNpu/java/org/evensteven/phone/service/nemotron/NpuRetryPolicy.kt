package org.evensteven.phone.service.nemotron

/**
 * Per-call retry policy for the NPU captions service (#834), NPU only.
 *
 * There is no fallback to another engine: the first failure of a call (binder death, an
 * engine error event, no answer while audio waits, a sustained high load, or
 * a probe/model load that overruns its budget) buys exactly one retry of the
 * `:npu` process. A second failure is terminal ([State.DEAD]); the caller
 * then stops captions with the existing unavailable state and a `[gap]`, and
 * the call itself is never touched. Pure Kotlin, one instance per call shared
 * by both sides, so a retry or the stop always moves both sides together.
 * The clock is injected; nothing here touches Android, binder or threads.
 *
 * [State.CLOSED] (the call ended, also while a bind was still running)
 * ignores every later trigger.
 */
class NpuRetryPolicy(
    private val nowMs: () -> Long,
    /** Model-load (whole probe handshake) budget per attempt; the CPU route needs more. */
    val loadTimeoutMs: Long,
) {
    constructor(nowMs: () -> Long) : this(nowMs, PROBE_LOAD_TIMEOUT_MS)


    enum class State { UNDECIDED, PROBING, READY, DEAD, CLOSED }

    enum class Reason(val token: String) {
        PROBE_TIMEOUT("probe_timeout"),
        PROBE_FAILED("probe_failed"),
        BINDER_DEATH("binder_death"),
        ERROR_EVENT("error_event"),
        NO_ANSWER("no_answer"),
        LOAD_HIGH("load_high"),
    }

    /** What the caller must do after a trigger: nothing, rebind once, or stop captions. */
    enum class Decision { NONE, RETRY, GIVE_UP }

    @Volatile
    var state: State = State.UNDECIDED
        private set

    /** 0 before the first probe, 1 on the first attempt, 2 on the one retry. */
    @Volatile
    var attempt: Int = 0
        private set

    /** The most recent failure; stays set after [Decision.GIVE_UP] for the log line. */
    @Volatile
    var failureReason: Reason? = null
        private set

    @Volatile
    var retryUsed: Boolean = false
        private set

    private var probeStartedAtMs: Long? = null
    private var audioWaitingSinceMs: Long? = null
    private var lastProgressAtMs: Long? = null
    private var loadAboveSinceMs: Long? = null
    private var closedAtMs: Long? = null

    /** Starts the first probe attempt; the [PROBE_LOAD_TIMEOUT_MS] budget runs from here. */
    @Synchronized
    fun beginProbe(): Boolean {
        if (state != State.UNDECIDED) return false
        state = State.PROBING
        attempt = 1
        probeStartedAtMs = nowMs()
        return true
    }

    /**
     * The service answered and loaded. Late answers after a give-up, a retry
     * already consumed by another trigger, or a close are refused.
     */
    @Synchronized
    fun markReady(): Boolean {
        if (state != State.PROBING) return false
        state = State.READY
        probeStartedAtMs = null
        lastProgressAtMs = nowMs()
        audioWaitingSinceMs = null
        loadAboveSinceMs = null
        return true
    }

    /** The call is over. Any later trigger or event is ignored. */
    @Synchronized
    fun close() {
        if (state == State.CLOSED) return
        state = State.CLOSED
        closedAtMs = nowMs()
        clearTimers()
    }

    /**
     * A production caller uses a fresh policy per call; this reset exists
     * so a following call on the same object (or a test) gets a fresh
     * retry budget, and [withinIdleRelease] says whether it lands inside
     * the 60 s window in which the `:npu` process still holds the loaded
     * recognizer.
     */
    @Synchronized
    fun resetForNewCall(): Boolean {
        if (state != State.CLOSED) return false
        state = State.UNDECIDED
        attempt = 0
        retryUsed = false
        failureReason = null
        closedAtMs = null
        clearTimers()
        return true
    }

    /** True while [closedAtMs] is set and less than [IDLE_RELEASE_MS] ago. */
    fun withinIdleRelease(): Boolean {
        val closedAt = closedAtMs ?: return false
        return nowMs() - closedAt < IDLE_RELEASE_MS
    }

    /** True only while the NPU side may still produce events for this call. */
    fun acceptsEvents(): Boolean = state == State.READY

    /** Service disconnected, binding died, or the binder peer died writing. */
    @Synchronized
    fun onBinderDeath(): Decision = fail(Reason.BINDER_DEATH)

    /** The service reported an engine error. */
    @Synchronized
    fun onErrorEvent(): Decision = fail(Reason.ERROR_EVENT)

    /** One probe attempt (bind/version/can-run/open) returned false. */
    @Synchronized
    fun onProbeFailed(): Decision = fail(Reason.PROBE_FAILED)

    /** Audio is waiting to be answered by the service, or it is not any more. */
    @Synchronized
    fun noteAudioWaiting(waiting: Boolean) {
        if (state != State.READY) return
        if (waiting) {
            if (audioWaitingSinceMs == null) audioWaitingSinceMs = nowMs()
        } else {
            audioWaitingSinceMs = null
        }
    }

    /** The service answered something (text, load or a handshake reply). */
    @Synchronized
    fun noteProgress() {
        if (state != State.READY && state != State.PROBING) return
        lastProgressAtMs = nowMs()
        audioWaitingSinceMs = null
    }

    /**
     * One load sample: busy processing time per wall second over the service's
     * last window, both sides together. Above [LOAD_LIMIT] for a continuous
     * [LOAD_SUSTAIN_MS] the attempt fails.
     */
    @Synchronized
    fun onLoad(load: Double): Decision {
        if (state != State.READY) return Decision.NONE
        if (load > LOAD_LIMIT) {
            val since = loadAboveSinceMs ?: nowMs().also { loadAboveSinceMs = it }
            if (nowMs() - since >= LOAD_SUSTAIN_MS) return fail(Reason.LOAD_HIGH)
        } else {
            loadAboveSinceMs = null
        }
        return Decision.NONE
    }

    /**
     * Probe/model load over [PROBE_LOAD_TIMEOUT_MS], or no answer for
     * [NO_ANSWER_MS] while audio waits.
     */
    @Synchronized
    fun checkTimeouts(): Decision {
        val now = nowMs()
        val probeStart = probeStartedAtMs
        if (state == State.PROBING && probeStart != null && now - probeStart > loadTimeoutMs) {
            return fail(Reason.PROBE_TIMEOUT)
        }
        val waitingSince = audioWaitingSinceMs
        val lastProgress = lastProgressAtMs
        if (state == State.READY && waitingSince != null && lastProgress != null &&
            now - waitingSince >= NO_ANSWER_MS && now - lastProgress >= NO_ANSWER_MS
        ) {
            return fail(Reason.NO_ANSWER)
        }
        return Decision.NONE
    }

    private fun fail(reason: Reason): Decision {
        if (state != State.PROBING && state != State.READY) return Decision.NONE
        failureReason = reason
        clearTimers()
        return if (!retryUsed) {
            // One retry of the :npu process per call: back to PROBING with a
            // fresh load budget, attempt 2. The caller closes the old
            // session, binds a new one and calls markReady() on success.
            retryUsed = true
            attempt++
            state = State.PROBING
            probeStartedAtMs = nowMs()
            Decision.RETRY
        } else {
            state = State.DEAD
            Decision.GIVE_UP
        }
    }

    private fun clearTimers() {
        probeStartedAtMs = null
        audioWaitingSinceMs = null
        lastProgressAtMs = null
        loadAboveSinceMs = null
    }

    companion object {
        /** Model-load (whole probe handshake) budget per attempt. */
        const val PROBE_LOAD_TIMEOUT_MS = 15_000L
        const val NO_ANSWER_MS = 5_000L
        const val LOAD_LIMIT = 1.0
        const val LOAD_SUSTAIN_MS = 15_000L

        /** Same window as the engine's idle destroy and the session's delayed unbind. */
        const val IDLE_RELEASE_MS = 60_000L
        const val MAX_ATTEMPTS = 2
    }
}
