package org.evensteven.phone.sip

/**
 * Remembers which views show the call's video and hands them to the core.
 *
 * Issues #819/#825: changing the camera restarts Linphone's capture source.
 * On the Galaxy S20 the new source started without a usable preview window,
 * so our own picture stayed black and the camera sent nothing. Nothing in the
 * UI changes on a flip, so the UI does not bind again; [rebindPreview] does it
 * for the engine.
 */
internal class VideoWindowBinder(
    private val setRemote: (Any?) -> Unit,
    private val setPreview: (Any?) -> Unit
) {
    private var preview: Any? = null

    /** Whether the other side's picture has a view to appear in. */
    var remoteBound = false
        private set

    /**
     * Null releases the view, so a finished screen is never kept alive here.
     * If one view fails, the other still gets its turn before the failure is thrown.
     */
    fun bind(remoteView: Any?, previewView: Any?) {
        preview = previewView
        remoteBound = remoteView != null
        try {
            setRemote(remoteView)
        } finally {
            setPreview(previewView)
        }
    }

    /**
     * Attaches the bound preview again. It goes through null first, because
     * the core may ignore a window it believes is already set.
     *
     * The remote picture is left alone: a flip does not touch the decoder, and
     * attaching that view again turned the other person's picture black for
     * seconds after most flips.
     */
    fun rebindPreview() {
        val view = preview ?: return
        try {
            setPreview(null)
        } finally {
            setPreview(view)
        }
    }
}
