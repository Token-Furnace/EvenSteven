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

/** Discard: the row goes, and neither a later start nor a retry brings the text back. */
internal fun discardHeldText(sql: org.evensteven.smspersistence.SqlDatabase, id: Long) {
    HeldTextQueue.schema(sql)
    HeldTextQueue.keyFor(sql, id)?.let { key ->
        val journal = SqliteDeliveryJournal(sql)
        journal.markAlertAnnounced(key)
        journal.clearRetry(key)
    }
    HeldTextQueue.remove(sql, id)
}

/** A retry stored the text: "not saved" is no longer true. */
internal fun clearStoredHeldText(
    sql: org.evensteven.smspersistence.SqlDatabase,
    wireIdentity: String,
    cleared: (Long) -> Unit,
) {
    HeldTextQueue.schema(sql)
    val id = HeldTextQueue.idFor(sql, wireIdentity) ?: return
    HeldTextQueue.remove(sql, id)
    cleared(id)
}
