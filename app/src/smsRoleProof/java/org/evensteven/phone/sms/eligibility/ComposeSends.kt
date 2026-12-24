package org.evensteven.phone.sms.eligibility

/** What the compose screen keeps when Android rebuilds it; [sendId] is set once Send was pressed. */
internal data class ComposeSaved(
    val text: String,
    val sendId: String?,
    /** Picture waiting for Send (#1106); kept with the text across a rebuild, never sent by one. */
    val pictureUri: String? = null,
)

/**
 * What a new or rebuilt compose screen does. Only [Edit] offers Send, and there is
 * no step that sends: any app can open this screen, so only the user's press may.
 */
internal sealed interface ComposeStep {
    data class Edit(val text: String, val pictureUri: String? = null) : ComposeStep
    data class Sending(val text: String, val sendId: String, val pictureUri: String? = null) : ComposeStep

    /** The process died during the send: the text may have gone out, so say that and never send again. */
    data class Interrupted(val text: String, val pictureUri: String? = null) : ComposeStep
    data object Done : ComposeStep
}

/** The compose sends of this process and the screen, if any, waiting for each. */
internal class ComposeSends {
    enum class State { RUNNING, ENDED }

    private val states = mutableMapOf<String, State>()
    private val watchers = mutableMapOf<String, () -> Unit>()
    private val failures = mutableMapOf<String, String>()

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

    /** Removes [watcher] only while it is still the registered one (rotation race, #1106 review). */
    @Synchronized
    fun unwatch(id: String, watcher: () -> Unit) {
        if (watchers[id] === watcher) watchers.remove(id)
    }

    /** Why the send [id] failed, remembered process-wide so a rebuilt screen can still offer the retry. */
    @Synchronized
    fun fail(id: String, reason: String) {
        failures[id] = reason
    }

    /** The failure for [id], taken once: its screen offers the retry, later screens do not repeat it. */
    @Synchronized
    fun takeFailure(id: String): String? = failures.remove(id)
}

/** [requested] is the text of the intent; once something was [saved] it no longer counts. */
internal fun composeStep(requested: String, saved: ComposeSaved?, sends: ComposeSends): ComposeStep {
    if (saved == null) return ComposeStep.Edit(requested)
    val sendId = saved.sendId ?: return ComposeStep.Edit(saved.text, saved.pictureUri)
    return when (sends.state(sendId)) {
        ComposeSends.State.RUNNING -> ComposeStep.Sending(saved.text, sendId, saved.pictureUri)
        ComposeSends.State.ENDED -> ComposeStep.Done
        null -> ComposeStep.Interrupted(saved.text, saved.pictureUri)
    }
}
