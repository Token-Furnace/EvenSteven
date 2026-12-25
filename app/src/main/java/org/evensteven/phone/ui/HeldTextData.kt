package org.evensteven.phone.ui

data class HeldTextRequest(val texts: List<HeldTextRow>)

data class HeldTextRow(
    val sender: String,
    val body: String,
    val reason: String,
    val trace: String,
) {
    companion object {
        const val EXTRA_SENDER = "extra_held_sender"
        const val EXTRA_BODY = "extra_held_body"
        const val EXTRA_REASON = "extra_held_reason"
        const val EXTRA_TRACE = "extra_held_trace"
    }
}
