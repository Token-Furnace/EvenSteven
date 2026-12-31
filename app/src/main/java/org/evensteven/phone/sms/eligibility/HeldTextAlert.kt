package org.evensteven.phone.sms.eligibility

import java.io.File

/** The order and the rules of a live "not saved" alert, free of Android types. */
internal object HeldTextAlert {
    fun raise(
        reason: String,
        roleHeld: () -> Boolean,
        enqueue: () -> Long?,
        deliveryKey: String = "",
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
        // Never waits for the agreement to texts: this notice may be the only
        // place where the user learns of the text.
        return if (runCatching { show(rowId ?: unqueuedHeldId(deliveryKey)) }.getOrDefault(false)) AlertOutcome.Posted
        else AlertOutcome.Suppressed("alert_post_failed")
    }
}

/**
 * The id of a notice whose text got no held row: below -1, and always the same
 * for one delivery, so a later store or discard of that delivery finds the notice.
 */
internal fun unqueuedHeldId(deliveryKey: String): Long {
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(deliveryKey.toByteArray())
    return -2L - (java.nio.ByteBuffer.wrap(digest).long and (Long.MAX_VALUE shr 1))
}

/**
 * Discard: the row goes, and neither a later start, a retry nor a redelivery
 * brings the text back. All of it or nothing; throws when it did not happen.
 * A negative [id] had no row when it was shown, yet the delivery [key] may have a
 * retry, or a row by now. Returns the row that was removed.
 */
internal fun discardHeldText(sql: org.evensteven.smspersistence.SqlDatabase, id: Long, key: String = ""): Long? {
    val journal = SqliteDeliveryJournal(sql)
    return sql.transaction {
        val delivery = if (id < 0) key.takeIf { it.isNotEmpty() } else HeldTextQueue.keyFor(sql, id)
        delivery?.let(journal::markDiscarded)
        val row = if (id < 0) delivery?.let { HeldTextQueue.idFor(sql, it) } else id
        row?.also { HeldTextQueue.remove(sql, it) }
    }
}

internal const val HELD_TEXT_DISCARD_DIR = "held-text-discarded"

/** The folder outside the database that remembers discarded delivery keys. */
internal fun heldTextDiscardMarkerDir(filesDir: File): File = File(filesDir, HELD_TEXT_DISCARD_DIR)

private fun discardMarkerFile(dir: File, key: String): File {
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
    return File(dir, digest.joinToString("") { "%02x".format(it.toInt() and 0xff) })
}

/** Notes a discard outside the database: only the delivery key, never the text or the sender. */
internal fun noteHeldTextDiscarded(dir: File?, key: String) {
    if (dir == null || key.isEmpty()) return
    runCatching {
        dir.mkdirs()
        discardMarkerFile(dir, key).writeText(key)
    }
}

internal fun isHeldTextDiscarded(dir: File?, key: String): Boolean =
    dir != null && key.isNotEmpty() && runCatching { discardMarkerFile(dir, key).isFile }.getOrDefault(false)

/**
 * Runs [discard] until it succeeds, then [onGone] with the row it removed. When every
 * try failed the text stays on the screen, for it would come back: it has a row, or
 * [retryPending]. Only a text that is nowhere but in its notice leaves all the same,
 * else Discard would never end without a working database. Its discard is noted in
 * [discardMarkerDir] so a later retry with a working database keeps it discarded.
 */
internal fun discardOrKeep(
    id: Long,
    discard: () -> Long?,
    retryPending: () -> Boolean,
    waitBeforeRetry: () -> Unit,
    discardKey: String = "",
    discardMarkerDir: File? = null,
    onGone: (rowId: Long?) -> Unit,
) {
    repeat(HELD_TEXT_TRIES) { attempt ->
        if (attempt > 0) waitBeforeRetry()
        runCatching(discard).onSuccess {
            noteHeldTextDiscarded(discardMarkerDir, discardKey)
            return onGone(it)
        }
    }
    if (id < 0 && !runCatching(retryPending).getOrDefault(false)) {
        noteHeldTextDiscarded(discardMarkerDir, discardKey)
        onGone(null)
    }
}

/**
 * Discard (or Close) tapped on the popup that shows row [id]. Only that text is
 * touched, also when a retry has put another one on top since. A text leaves the
 * screen when [deleteKept] reports it gone; if that fails it stays. One delivery can
 * have been shown under two ids, before and after it got its row: both go.
 */
internal fun onHeldTextDiscarded(
    id: Long,
    key: String,
    deleteKept: (id: Long, key: String, onGone: (rowId: Long?) -> Unit) -> Unit,
    hide: (id: Long) -> Unit,
) {
    // Neither row nor delivery: Android refused the text, and the notice is all there is.
    if (id < 0 && key.isEmpty()) return hide(id)
    deleteKept(id, key) { rowId ->
        setOfNotNull(id, rowId, key.takeIf { it.isNotEmpty() }?.let(::unqueuedHeldId)).forEach(hide)
    }
}

/**
 * A notice's intent outlives its text: Recents starts it again after a Discard
 * or a retry, in a new process. So the popup opens only when [isKept] says the
 * text is still held. A failed read proves nothing: it is asked again. After the
 * last try the popup of a row stays closed, for the row still holds the text. A
 * text without a row (negative [id]) is shown: its notice is the only copy.
 */
internal fun openHeldTextIfKept(
    id: Long,
    isKept: (id: Long) -> Boolean,
    waitBeforeRetry: () -> Unit,
    show: () -> Unit,
    gone: () -> Unit,
) {
    repeat(HELD_TEXT_TRIES) { attempt ->
        if (attempt > 0) waitBeforeRetry()
        val kept = runCatching { isKept(id) }.getOrNull() ?: return@repeat
        return if (kept) show() else gone()
    }
    if (id < 0) show()
}

/** Whether "not saved" is still true for the text of a notice. */
internal fun isStillHeld(sql: org.evensteven.smspersistence.SqlDatabase, id: Long, key: String): Boolean {
    val journal = SqliteDeliveryJournal(sql)
    return if (id < 0) !journal.isSettled(key) else HeldTextQueue.isKept(sql, id)
}

internal const val HELD_TEXT_TRIES = 5

/** Shows the texts still held at the start. [checked] runs last, also when nothing is held or a step fails. */
internal fun checkHeldTexts(queue: () -> Unit, journal: () -> Unit, checked: () -> Unit) {
    try {
        runCatching(queue)
        runCatching(journal)
    } finally {
        checked()
    }
}
