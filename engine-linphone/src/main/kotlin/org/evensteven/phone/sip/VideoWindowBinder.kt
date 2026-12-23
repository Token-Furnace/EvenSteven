package org.evensteven.phone.sip

/**
 * Remembers which views show the call's video and hands them to the core.
 *
 * Issues #819/#825: changing the camera restarts Linphone's capture source.
 * On the Galaxy S20 the new source started without a usable preview window
 * and both pictures stayed black. Nothing in the UI changes on a flip, so
 * the UI does not bind again; [rebind] does it for the engine.
 */
internal class VideoWindowBinder(
    private val setRemote: (Any?) -> Unit,
    private val setPreview: (Any?) -> Unit
) {
    private var remote: Any? = null
    private var preview: Any? = null

    /** Null releases the view, so a finished screen is never kept alive here. */
    fun bind(remoteView: Any?, previewView: Any?) {
        remote = remoteView
        preview = previewView
        setRemote(remoteView)
        setPreview(previewView)
    }

    /**
     * Attaches the bound views again. Each goes through null first, because
     * the core may ignore a window it believes is already set. A view that is
     * not bound stays unbound: a hidden remote picture must not return (#631).
     * If clearing one view fails, that view is still set again and the other
     * view still gets its turn; the first failure is thrown at the end.
     */
    fun rebind() {
        try {
            remote?.let { reattach(setRemote, it) }
        } finally {
            preview?.let { reattach(setPreview, it) }
        }
    }

    private fun reattach(set: (Any?) -> Unit, view: Any) {
        try {
            set(null)
        } finally {
            set(view)
        }
    }
}
