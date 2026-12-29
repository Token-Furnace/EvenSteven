package org.evensteven.phone.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

data class HeldTextRequest(val texts: List<HeldTextRow>)

data class HeldTextRow(
    val sender: String,
    val body: String,
    val reason: String,
    val trace: String,
    val id: Long = -1L,
) {
    companion object {
        const val EXTRA_SENDER = "extra_held_sender"
        const val EXTRA_BODY = "extra_held_body"
        const val EXTRA_REASON = "extra_held_reason"
        const val EXTRA_TRACE = "extra_held_trace"
        const val EXTRA_ROW_ID = "extra_held_row_id"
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

    fun add(row: HeldTextRow) = state.update { now ->
        if (row.id in now.gone || now.waiting.any { it.id == row.id }) now
        else now.copy(waiting = now.waiting + row)
    }

    /** Discarded or stored after all. -1 names no row, so it is never marked gone. */
    fun remove(id: Long) = state.update { now ->
        if (id == -1L) now else State(now.waiting.filter { it.id != id }, now.gone + id)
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
