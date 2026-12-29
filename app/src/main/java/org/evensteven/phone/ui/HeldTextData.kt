package org.evensteven.phone.ui

import android.content.Context
import android.content.Intent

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

/** Manifest alias of [MainActivity] that is not exported: only this app's own notices can start it. */
const val HELD_TEXT_ENTRY = "org.evensteven.phone.ui.HeldTextEntry"

/** Held-text details count only when they came in through [HELD_TEXT_ENTRY]. */
fun openedAsHeldText(componentClass: String?): Boolean = componentClass == HELD_TEXT_ENTRY

/** The one way to open the held-text dialog from a notice. */
fun heldTextIntent(context: Context): Intent = Intent()
    .setClassName(context, HELD_TEXT_ENTRY)
    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    .putExtra(MainActivity.EXTRA_OPEN_HELD_TEXT, true)
