package org.evensteven.phone.voicemail

/**
 * Turning voicemail off empties the store on the mailbox worker, behind a check that may still run.
 * Turning it on again before that would send the text and then lose the new setup to the cleanup, so
 * it waits here. A second tap while one waits adds nothing.
 */
internal class CleanupGate(private val execute: (() -> Unit) -> Unit) {
    private var cleanups = 0
    private var waiting = false

    fun cleanUp(work: () -> Unit) {
        synchronized(this) { cleanups++ }
        execute {
            try {
                work()
            } finally {
                synchronized(this) { cleanups-- }
            }
        }
    }

    /** Runs [work] at once, or right after the cleanup. */
    fun whenClean(work: () -> Unit) {
        val clean = synchronized(this) {
            if (waiting) return
            waiting = cleanups > 0
            !waiting
        }
        if (clean) return work()
        execute {
            synchronized(this) { waiting = false }
            work()
        }
    }
}
