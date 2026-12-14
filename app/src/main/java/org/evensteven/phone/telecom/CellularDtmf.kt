package org.evensteven.phone.telecom

/** Main-thread only. A delayed stop belongs to one press, even on the same call. */
internal class CellularDtmf<T : Any>(
    private val play: (T, Char) -> Unit,
    private val stop: (T) -> Unit,
    private val schedule: (Runnable, Long) -> Boolean,
) {
    private class Press<T>(val call: T)
    private var current: Press<T>? = null

    fun send(call: T, digit: Char) {
        if (digit !in "0123456789*#") return
        finish()
        val press = Press(call)
        current = press
        try {
            play(call, digit)
            val timeout = Runnable { if (current === press) finish() }
            if (!schedule(timeout, 180L)) timeout.run()
        } catch (_: RuntimeException) {
            if (current === press) finish()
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
