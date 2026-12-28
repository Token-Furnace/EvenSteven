package org.evensteven.phone.sip

/**
 * #831: one call at a time waits for Android to confirm the headset link before
 * its player opens on Bluetooth. The wait ends when the link is up, when the
 * timer runs out, or when another call starts a wait: the earlier call then gets
 * its device at once, because it still wants the headset.
 *
 * Not thread safe: main thread only.
 */
class BluetoothLinkWait(
    private val now: () -> Long,
    private val startTimer: (Runnable) -> Unit,
    private val stopTimer: (Runnable) -> Unit,
    private val isConfirmed: () -> Boolean = { true }
) {
    /** Why a wait ended; [word] is what the call log says. */
    enum class End(val word: String) {
        LINK_UP("link up"),
        TIMEOUT("timeout"),
        OTHER_CALL("another call waits")
    }

    private class Wait(val key: String, val startedMs: Long, val onEnd: (End, Long) -> Unit) {
        lateinit var timer: Runnable
        var rechecked = false
    }

    private var wait: Wait? = null

    /** The call that waits, or null. */
    val pendingKey: String? get() = wait?.key

    /** [onEnd] runs once, unless the wait is cancelled, with the reason and the milliseconds waited. */
    fun start(key: String, onEnd: (End, Long) -> Unit) {
        finish(End.OTHER_CALL)
        val started = Wait(key, now(), onEnd)
        started.timer = timeoutRunnable(started)
        wait = started
        startTimer(started.timer)
    }

    private fun timeoutRunnable(started: Wait): Runnable = Runnable {
        if (wait !== started) return@Runnable
        val outcome = BluetoothAudioRoutePolicy.linkWaitOutcome(
            End.TIMEOUT, isConfirmed(), if (started.rechecked) 1 else 0
        )
        if (outcome == BluetoothAudioRoutePolicy.LinkWaitOutcome.RECHECK_ONCE) {
            started.rechecked = true
            started.timer = timeoutRunnable(started)
            startTimer(started.timer)
            return@Runnable
        }
        finish(End.TIMEOUT)
    }

    fun finish(end: End) {
        val ended = wait ?: return
        cancel()
        ended.onEnd(end, now() - ended.startedMs)
    }

    fun cancel() {
        wait?.let { stopTimer(it.timer) }
        wait = null
    }
}
