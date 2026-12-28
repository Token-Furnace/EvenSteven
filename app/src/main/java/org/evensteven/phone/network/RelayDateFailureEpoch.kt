package org.evensteven.phone.network

/**
 * #1209 stale-completion guard for async relay-setup test verdicts: the
 * completion applies only when the relay's ensure call still belongs to the
 * current epoch (stop/start/state loss bumped it otherwise) and the key was
 * actually ensured. Unknown key (relay torn down or never ensured here) or
 * epoch mismatch (stop/start raced the test) discards the completion.
 */
internal fun relayDateFailureStale(ensureEpoch: Map<String, Int>, epochNow: Int, key: String): Boolean {
    val seen = ensureEpoch[key] ?: return true
    return seen != epochNow
}
