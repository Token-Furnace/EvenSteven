package org.evensteven.phone.sms.eligibility

/** What the compose screen keeps when Android rebuilds it; [sendId] is set once Send was pressed. */
internal data class ComposeSaved(val text: String, val sendId: String?)

/** What a new or rebuilt compose screen does. Only [Edit] offers Send. */
internal sealed interface ComposeStep {
    data class Edit(val text: String) : ComposeStep
    data class Send(val text: String) : ComposeStep
    data class Sending(val text: String, val sendId: String) : ComposeStep

    /** The process died during the send: the text may have gone out, so say that and never send again. */
    data class Interrupted(val text: String) : ComposeStep
    data object Done : ComposeStep
}

/** The compose sends of this process and the screen, if any, waiting for each. */
internal class ComposeSends {
    enum class State { RUNNING, ENDED }

    private val states = mutableMapOf<String, State>()
    private val watchers = mutableMapOf<String, () -> Unit>()

    @Synchronized
    fun begin(id: String) {
        states[id] = State.RUNNING
    }

    /** Null: not started by this process. */
    @Synchronized
    fun state(id: String): State? = states[id]

    fun end(id: String) {
        val watcher = synchronized(this) {
            states[id] = State.ENDED
            watchers.remove(id)
        }
        watcher?.invoke()
    }

    /** Calls [onEnd] once, at once if the send already ended. A newer screen replaces an older one. */
    fun watch(id: String, onEnd: () -> Unit) {
        val ended = synchronized(this) {
            (states[id] == State.ENDED).also { if (!it) watchers[id] = onEnd }
        }
        if (ended) onEnd()
    }

    @Synchronized
    fun unwatch(id: String) {
        watchers.remove(id)
    }
}

/** [requested] is the text of the intent; once something was [saved] it no longer counts. */
internal fun composeStep(requested: String, sendAtOnce: Boolean, saved: ComposeSaved?, sends: ComposeSends): ComposeStep {
    if (saved == null) return if (sendAtOnce) ComposeStep.Send(requested) else ComposeStep.Edit(requested)
    val sendId = saved.sendId ?: return ComposeStep.Edit(saved.text)
    return when (sends.state(sendId)) {
        ComposeSends.State.RUNNING -> ComposeStep.Sending(saved.text, sendId)
        ComposeSends.State.ENDED -> ComposeStep.Done
        null -> ComposeStep.Interrupted(saved.text)
    }
}
