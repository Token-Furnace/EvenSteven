package org.evensteven.phone.telecom

/** Main-thread only. A delayed stop belongs to one press, even on the same call. */
class CellularDtmf<T : Any>(
    private val play: (T, Char) -> Unit,
    private val stop: (T) -> Unit,
    private val schedule: (Runnable, Long) -> Boolean,
) {
    private class Press<T>(val call: T)
    private var current: Press<T>? = null

    /**
     * Issue #749: false = the press was NOT accepted (invalid digit, or the
     * tone player threw) so callers must not present it as entered. The
     * exception is still swallowed for tone-state safety, just no longer
     * reported as success.
     */
    fun send(call: T, digit: Char): Boolean {
        if (digit !in "0123456789*#") return false
        finish()
        val press = Press(call)
        current = press
        return try {
            play(call, digit)
            val timeout = Runnable { if (current === press) finish() }
            if (!schedule(timeout, 180L)) timeout.run()
            true
        } catch (_: RuntimeException) {
            if (current === press) finish()
            false
        }
    }

    fun disconnected(call: T) {
        if (current?.call === call) current = null
    }

    fun finish() {
        val press = current ?: return
        current = null
        runCatching { stop(press.call) }
    }
}
