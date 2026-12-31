package org.evensteven.phone.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

data class HeldTextRequest(val texts: List<HeldTextRow>)

data class HeldTextRow(
    val sender: String,
    val body: String,
    val reason: String,
    val trace: String,
    val id: Long = -1L,
    /** The delivery it came from; empty for a text Android refused. */
    val key: String = "",
) {
    companion object {
        const val EXTRA_SENDER = "extra_held_sender"
        const val EXTRA_BODY = "extra_held_body"
        const val EXTRA_REASON = "extra_held_reason"
        const val EXTRA_TRACE = "extra_held_trace"
        const val EXTRA_ROW_ID = "extra_held_row_id"
        const val EXTRA_KEY = "extra_held_key"
    }
}

/** Held texts raised while this process lives, for the popup that comes by itself. */
internal object HeldTextLive {
    data class State(val waiting: List<HeldTextRow> = emptyList(), val gone: Set<Long> = emptySet()) {
        /** The tapped notice's text, else the oldest one waiting. */
        fun popup(tapped: HeldTextRow?): HeldTextRow? =
            tapped?.takeUnless { it.id in gone } ?: waiting.firstOrNull()
    }

    val state = MutableStateFlow(State())

    /**
     * Adds [row] once per delivery and returns the id it is shown under. A delivery
     * first shown without a held row (negative id) takes over the id of its row later.
     */
    fun add(row: HeldTextRow): Long {
        fun State.same() = waiting.indexOfFirst { it.id == row.id || (row.key.isNotEmpty() && it.key == row.key) }
        val after = state.updateAndGet { now ->
            val at = now.same()
            when {
                row.id in now.gone -> now
                at < 0 -> now.copy(waiting = now.waiting + row)
                now.waiting[at].id < 0 && row.id > 0 -> now.copy(waiting = now.waiting.toMutableList().also { it[at] = row })
                else -> now
            }
        }
        return after.waiting.getOrNull(after.same())?.id ?: row.id
    }

    /** Discarded or stored after all. -1 names no row, so it is never marked gone. */
    fun remove(id: Long) = state.update { now ->
        if (id == -1L) now else State(now.waiting.filter { it.id != id }, now.gone + id)
    }
}

/**
 * Whether the texts that were not saved have been looked for. The search runs on
 * its own thread and again when the texting role changes, so an answer counts only
 * for the role state (the key) it was started with, and only from the newest search.
 */
internal class HeldTextCheck {
    private var checkedFor by mutableStateOf<Any?>(null)
    private var newest: Any? = null

    /** Starts a search; the result is to be called, on the main thread, when it has ended. */
    fun begin(key: Any): () -> Unit {
        val search = Any()
        newest = search
        return { if (newest === search) checkedFor = key }
    }

    fun isDone(key: Any): Boolean = checkedFor == key
}

/**
 * Notices tapped one after another. Each tap is looked up on its own thread, so an
 * older one can be ready last: it must not replace the text of the newer tap.
 */
internal class HeldTextTaps(private val select: (HeldTextRow) -> Unit) {
    private var latest = 0

    @Synchronized
    fun begin(): Int = ++latest

    /** The text of [tap] may be shown: at once for the newest tap, else after the texts before it. */
    @Synchronized
    fun ready(tap: Int, row: HeldTextRow) {
        if (tap == latest) select(row) else HeldTextLive.add(row)
    }
}

/** Manifest alias of [MainActivity] that is not exported: only this app's own notices can start it. */
const val HELD_TEXT_ENTRY = "org.evensteven.phone.ui.HeldTextEntry"

/** Held-text details count only when they came in through [HELD_TEXT_ENTRY]. */
fun openedAsHeldText(componentClass: String?): Boolean = componentClass == HELD_TEXT_ENTRY

/** Stable filter data makes each held-text notice a distinct PendingIntent identity. */
internal fun heldTextIntentData(rowId: Long): String = "evensteven://held-text/" + rowId

/** The one way to open the held-text dialog from a notice; each row opens its own. */
fun heldTextIntent(context: Context, rowId: Long): Intent = Intent()
    .setData(Uri.parse(heldTextIntentData(rowId)))
    .setClassName(context, HELD_TEXT_ENTRY)
    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    .putExtra(MainActivity.EXTRA_OPEN_HELD_TEXT, true)
