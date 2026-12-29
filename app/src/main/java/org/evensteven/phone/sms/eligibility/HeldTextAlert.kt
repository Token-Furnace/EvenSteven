package org.evensteven.phone.sms.eligibility

/** The order and the rules of a live "not saved" alert, free of Android types. */
internal object HeldTextAlert {
    fun raise(
        reason: String,
        roleHeld: () -> Boolean,
        consented: () -> Boolean,
        enqueue: () -> Long?,
        show: (rowId: Long) -> Boolean,
    ): AlertOutcome {
        // Kept copies are quiet without the role (the role-loss notice covers
        // them). A text with no copy anywhere is never gated on it.
        if (reason != STORE_SAVE_FAILED) {
            val held = runCatching(roleHeld)
            if (held.isFailure) return AlertOutcome.Suppressed("gate_exception")
            if (held.getOrDefault(false).not()) return AlertOutcome.Suppressed("role_lost")
        }
        val rowId = runCatching(enqueue).getOrNull()
        // Queued: it waits for the user's consent. Not queued: the notice is
        // the only copy, so it goes out.
        if (rowId != null && !runCatching(consented).getOrDefault(false)) {
            return AlertOutcome.Suppressed("texts_not_agreed")
        }
        return if (runCatching { show(rowId ?: unqueuedId()) }.getOrDefault(false)) AlertOutcome.Posted
        else AlertOutcome.Suppressed("alert_post_failed")
    }

    /** Below -1 and different each time, so two such notices stay apart. */
    private fun unqueuedId(): Long = -2L - (System.nanoTime() and (Long.MAX_VALUE shr 1))
}

/**
 * Discard: the row goes, and neither a later start, a retry nor a redelivery
 * brings the text back. All of it or nothing; throws when it did not happen.
 */
internal fun discardHeldText(sql: org.evensteven.smspersistence.SqlDatabase, id: Long) {
    HeldTextQueue.schema(sql)
    val journal = SqliteDeliveryJournal(sql)
    sql.transaction {
        HeldTextQueue.keyFor(sql, id)?.let(journal::markDiscarded)
        HeldTextQueue.remove(sql, id)
    }
}

/**
 * Discard (or Close) tapped on the popup that shows row [id]. Only that row is
 * touched, also when a retry has put another text on top since. A kept text
 * leaves the screen when [deleteKept] reports it gone; if that fails it stays.
 */
internal fun onHeldTextDiscarded(
    id: Long,
    deleteKept: (id: Long, onGone: () -> Unit) -> Unit,
    hide: (id: Long) -> Unit,
) {
    // A negative id has no row: the notice was the only copy.
    if (id < 0) hide(id) else deleteKept(id) { hide(id) }
}

/**
 * A notice's intent outlives its text: Recents starts it again after a Discard
 * or a retry, in a new process. So the popup opens only when [isKept] says the
 * row is there. A failed read proves nothing: it is asked again, and after the
 * last try the popup stays closed. The notice then still holds the text.
 */
internal fun openHeldTextIfKept(
    id: Long,
    isKept: (id: Long) -> Boolean,
    waitBeforeRetry: () -> Unit,
    show: () -> Unit,
    gone: () -> Unit,
) {
    repeat(HELD_TEXT_READ_TRIES) { attempt ->
        if (attempt > 0) waitBeforeRetry()
        val kept = runCatching { isKept(id) }.getOrNull() ?: return@repeat
        return if (kept) show() else gone()
    }
}

internal const val HELD_TEXT_READ_TRIES = 5

/** A retry stored the text: "not saved" is no longer true. */
internal fun clearStoredHeldText(
    sql: org.evensteven.smspersistence.SqlDatabase,
    wireIdentity: String,
    cleared: (Long) -> Unit,
) {
    HeldTextQueue.schema(sql)
    val id = HeldTextQueue.idFor(sql, wireIdentity) ?: return
    runCatching { HeldTextQueue.remove(sql, id) }
    cleared(id)
}
