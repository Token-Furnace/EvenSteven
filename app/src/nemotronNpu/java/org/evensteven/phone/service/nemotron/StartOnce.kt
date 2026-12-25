package org.evensteven.phone.service.nemotron

/**
 * One start of the decoders when two threads may ask for it: the call's own
 * start and the probe thread that has just finished. [start] checks and starts
 * under its own lock and returns false for the slower thread as well. That is
 * not a failure: [onFailed] would close the session that is already working.
 */
internal fun startOnce(running: () -> Boolean, start: () -> Boolean, onFailed: () -> Unit): Boolean {
    if (running()) return false
    if (start()) return true
    if (!running()) onFailed()
    return false
}
