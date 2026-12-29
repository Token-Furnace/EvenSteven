package org.evensteven.phone.voicemail

/** A new identity for each confirmation, even when the same message is deleted again. */
class DeleteWindow internal constructor()

/** All transitions run inside the store's synchronized update, alongside mailbox sync. */
internal class VoicemailDeletes(
    private val update: ((VoicemailState) -> VoicemailState) -> Unit,
    private val schedule: (Long, () -> Unit) -> Unit,
    private val flush: () -> Unit,
) {
    fun request(uid: Long) {
        val window = DeleteWindow()
        var accepted = false
        update { state ->
            if (state.phase != VoicemailPhase.READY || uid in state.pendingDelete ||
                state.messages.none { it.uid == uid }
            ) return@update state
            accepted = true
            state.copy(
                pendingDelete = state.pendingDelete + uid,
                undoWindows = state.undoWindows + (uid to window),
            )
        }
        if (!accepted) return
        schedule(5_000L) {
            var expired = false
            update { state ->
                if (state.undoWindows[uid] !== window) return@update state
                expired = true
                state.copy(undoWindows = state.undoWindows - uid)
            }
            if (expired) flush()
        }
    }

    fun undo(uid: Long, window: DeleteWindow) {
        update { state ->
            if (state.undoWindows[uid] !== window) return@update state
            state.copy(pendingDelete = state.pendingDelete - uid, undoWindows = state.undoWindows - uid)
        }
    }
}
