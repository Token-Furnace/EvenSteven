package org.evensteven.phone.sip

/**
 * Calls that are on a short hold of our own to get a new microphone stream (#1564).
 *
 * The user did not ask for this hold, so it does not show as one and ends by itself: resumed as soon
 * as the core reports Paused, and tried again here when that fails. Nothing else has to happen for
 * it: a muted call or an app off screen must not keep it on hold. When every try fails, [onStuck]
 * makes the hold visible, so the user can resume. If the user presses Hold meanwhile, it is theirs.
 */
internal class LinphoneMicReopen(
    private val resume: (key: String) -> Boolean,
    private val later: (delayMs: Long, task: () -> Unit) -> Unit,
    private val onStuck: (key: String) -> Unit,
) {

    private class Hold {
        var tries = 0
        var waiting = false
    }

    private val holds = HashMap<String, Hold>()

    fun start(key: String) {
        holds[key] = Hold()
    }

    fun isRunning(key: String): Boolean = key in holds

    /** Sound runs again, the call ended, or the user took over. @return true when the hold was ours until now. */
    fun finish(key: String): Boolean = holds.remove(key) != null

    /**
     * The core reports Paused: also a second time, when the other side refused our resume.
     * Never resumes at once, because the core still has to acknowledge the hold.
     */
    fun onPaused(key: String) {
        val hold = holds[key] ?: return
        if (hold.waiting) return
        if (hold.tries == RESUME_DELAYS_MS.size) {
            holds.remove(key)
            onStuck(key)
            return
        }
        hold.waiting = true
        later(RESUME_DELAYS_MS[hold.tries]) {
            if (holds[key] === hold) {
                hold.waiting = false
                hold.tries++
                if (!resume(key)) onPaused(key)
            }
        }
    }

    companion object {
        /** Wait before each try to resume, about 4 seconds in all. */
        val RESUME_DELAYS_MS = longArrayOf(0, 250, 500, 1000, 2000)
    }
}
