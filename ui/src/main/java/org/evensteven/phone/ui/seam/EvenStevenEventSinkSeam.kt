package org.evensteven.phone.ui.seam

import org.evensteven.remotecontrol.EvenStevenEvent
import org.evensteven.remotecontrol.EvenStevenEventDispatcher

/**
 * EvenSteven live-call event emission sink for screens (#20 diagnostics seam).
 *
 * Screens receive this as an injected parameter from the composition root so
 * the app-only diagnostics package (`EvenStevenEvents`) stays behind the
 * boundary: every emission the screen makes goes through this sink with
 * identical kind/text/category semantics (verbatim strings, same default
 * screens and gates), and the app-side implementation delegates to
 * [org.evensteven.phone.diagnostics.EvenStevenEvents].
 */
interface EvenStevenEventSinkSeam {

    /**
     * Press emission, gated by the same runtime master switch as every other
     * app-side emission; [screen] defaults to `incall` exactly like the
     * diagnostics entry point.
     */
    fun press(
        tag: String,
        before: String? = null,
        after: String? = null,
        key: String? = null,
        screen: String = "incall",
    ): EvenStevenEvent?

    /**
     * Text emission (toast/status_line/dialog categories), gated like every
     * other app-side emission; [screen] defaults to `app` exactly like the
     * diagnostics entry point.
     */
    fun text(
        kind: String,
        text: String,
        screen: String = "app",
    ): EvenStevenEvent?

    /** The live emitter core screens hand to emission-decision helpers. */
    val dispatcher: EvenStevenEventDispatcher
}
