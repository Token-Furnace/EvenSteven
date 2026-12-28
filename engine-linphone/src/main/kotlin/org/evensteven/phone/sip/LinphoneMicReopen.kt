package org.evensteven.phone.sip

/**
 * Calls that are on a short hold of our own to get a new microphone stream (#1564).
 *
 * The user did not ask for this hold, so it must not show as one, and it ends by itself as soon as
 * the core reports Paused. If the user presses Hold meanwhile, the hold becomes theirs and stays.
 */
internal class LinphoneMicReopen {

    private val running = HashSet<String>()

    fun start(key: String) {
        running += key
    }

    fun isRunning(key: String): Boolean = key in running

    /** Ends our part for [key]. @return true when the hold was ours until now. */
    fun finish(key: String): Boolean = running.remove(key)
}
