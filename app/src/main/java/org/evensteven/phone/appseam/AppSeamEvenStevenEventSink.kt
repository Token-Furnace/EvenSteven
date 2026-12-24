package org.evensteven.phone.appseam

import org.evensteven.phone.diagnostics.EvenStevenEvents
import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam
import org.evensteven.remotecontrol.EvenStevenEvent
import org.evensteven.remotecontrol.EvenStevenEventDispatcher

/**
 * App-side implementation of the screen event sink (#20 diagnostics seam):
 * every member delegates to [EvenStevenEvents] with identical arguments, so
 * kind/text/category semantics, default screens and the runtime master-switch
 * gate are byte-for-byte the direct calls screens made before.
 */
object AppSeamEvenStevenEventSink : EvenStevenEventSinkSeam {

    override fun press(
        tag: String,
        before: String?,
        after: String?,
        key: String?,
        screen: String,
    ): EvenStevenEvent? = EvenStevenEvents.press(tag, before, after, key, screen)

    override fun text(
        kind: String,
        text: String,
        screen: String,
    ): EvenStevenEvent? = EvenStevenEvents.text(kind, text, screen)

    override val dispatcher: EvenStevenEventDispatcher
        get() = EvenStevenEvents.dispatcher
}
