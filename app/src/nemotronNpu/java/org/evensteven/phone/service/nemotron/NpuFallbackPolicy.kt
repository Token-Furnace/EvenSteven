package org.evensteven.phone.service.nemotron

/**
 * Choice between the lab NPU service and the CPU Nemotron engine, and the
 * mid-call fallback rules (#834). Pure Kotlin, one instance per call shared
 * by both sides, so a switch always moves both sides together. The clock is
 * injected; nothing here touches Android, binder or threads.
 *
 * The switch to the CPU is one-way: once in [State.CPU] nothing moves back,
 * and [State.CLOSED] (the call ended, also while a bind was still running)
 * ignores every later trigger.
 */
class NpuFallbackPolicy(private val nowMs: () -> Long) {

    enum class State { UNDECIDED, PROBING, NPU, CPU, CLOSED }

    enum class Reason { BIND_TIMEOUT, SERVICE_LOST, ERROR_EVENT, NO_ANSWER, LOAD_HIGH }

    @Volatile
    var state: State = State.UNDECIDED
        private set

    @Volatile
    var fallbackReason: Reason? = null
        private set

    private var bindStartedAtMs: Long? = null
    private var audioWaitingSinceMs: Long? = null
    private var lastProgressAtMs: Long? = null
    private var loadAboveSinceMs: Long? = null

    /** Starts the service attempt; the 5 s bind/load budget runs from here. */
    @Synchronized
    fun beginProbe(): Boolean {
        if (state != State.UNDECIDED) return false
        state = State.PROBING
        bindStartedAtMs = nowMs()
        return true
    }

    /** The service answered and loaded. Late answers after a switch or a close are refused. */
    @Synchronized
    fun markNpuReady(): Boolean {
        if (state != State.PROBING) return false
        state = State.NPU
        bindStartedAtMs = null
        lastProgressAtMs = nowMs()
        return true
    }

    /** Picks the CPU engine from the start (service unusable). Terminal, with no fallback reason. */
    @Synchronized
    fun chooseCpu(): Boolean {
        if (state == State.CPU || state == State.CLOSED) return false
        state = State.CPU
        clearTimers()
        return true
    }

    /** The call is over. Any later trigger or event is ignored. */
    @Synchronized
    fun close() {
        state = State.CLOSED
        clearTimers()
    }

    /** True only while the NPU side may still produce events for this call. */
    fun acceptsNpuEvents(): Boolean = state == State.NPU

    /** Service disconnected, binding died, or the binder peer died writing. */
    @Synchronized
    fun onServiceLost(): Boolean = switchToCpu(Reason.SERVICE_LOST)

    /** Alias for [onServiceLost]: same fact, whichever callback reported it. */
    @Synchronized
    fun onBinderDead(): Boolean = switchToCpu(Reason.SERVICE_LOST)

    /** The service reported an engine error. */
    @Synchronized
    fun onErrorEvent(): Boolean = switchToCpu(Reason.ERROR_EVENT)

    /** Audio is waiting to be answered by the service, or it is not any more. */
    @Synchronized
    fun noteAudioWaiting(waiting: Boolean) {
        if (state != State.NPU) return
        if (waiting) {
            if (audioWaitingSinceMs == null) audioWaitingSinceMs = nowMs()
        } else {
            audioWaitingSinceMs = null
        }
    }

    /** The service answered something (text, load or a handshake reply). */
    @Synchronized
    fun noteProgress() {
        if (state != State.NPU && state != State.PROBING) return
        lastProgressAtMs = nowMs()
        audioWaitingSinceMs = null
    }

    /**
     * One load sample: busy processing time per wall second over the service's
     * last window, both sides together. Above [LOAD_LIMIT] for a continuous
     * [LOAD_SUSTAIN_MS] the call moves to the CPU.
     */
    @Synchronized
    fun onLoad(load: Double): Boolean {
        if (state != State.NPU) return false
        if (load > LOAD_LIMIT) {
            val since = loadAboveSinceMs ?: nowMs().also { loadAboveSinceMs = it }
            if (nowMs() - since >= LOAD_SUSTAIN_MS) return switchToCpu(Reason.LOAD_HIGH)
        } else {
            loadAboveSinceMs = null
        }
        return false
    }

    /** Bind/load over [BIND_TIMEOUT_MS], or no answer for [NO_ANSWER_MS] while audio waits. */
    @Synchronized
    fun checkTimeouts(): Boolean {
        val now = nowMs()
        val bindStart = bindStartedAtMs
        if (state == State.PROBING && bindStart != null && now - bindStart > BIND_TIMEOUT_MS) {
            return switchToCpu(Reason.BIND_TIMEOUT)
        }
        val waitingSince = audioWaitingSinceMs
        val lastProgress = lastProgressAtMs
        if (state == State.NPU && waitingSince != null && lastProgress != null &&
            now - waitingSince >= NO_ANSWER_MS && now - lastProgress >= NO_ANSWER_MS
        ) {
            return switchToCpu(Reason.NO_ANSWER)
        }
        return false
    }

    private fun switchToCpu(reason: Reason): Boolean {
        if (state != State.NPU && state != State.PROBING) return false
        state = State.CPU
        fallbackReason = reason
        clearTimers()
        return true
    }

    private fun clearTimers() {
        bindStartedAtMs = null
        audioWaitingSinceMs = null
        lastProgressAtMs = null
        loadAboveSinceMs = null
    }

    companion object {
        const val BIND_TIMEOUT_MS = 5_000L
        const val NO_ANSWER_MS = 5_000L
        const val LOAD_LIMIT = 1.0
        const val LOAD_SUSTAIN_MS = 10_000L
    }
}
