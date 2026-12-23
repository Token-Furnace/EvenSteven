package org.evensteven.phone.ui.seam

import org.evensteven.remotecontrol.EvenStevenEvent
import org.evensteven.remotecontrol.EvenStevenEventDispatcher
import org.evensteven.remotecontrol.EvenStevenEventSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #20 sink-seam exercises at the :ui boundary, driven ONLY through hand-written
 * fakes (no mocking library): the seam fake records emissions, both branches of
 * every member (default screens vs explicit, optional press args present vs
 * absent, dispatcher enabled vs disabled).
 */
class EvenStevenEventSinkSeamFakesTest {

    private class FakeSink : EvenStevenEventSinkSeam {
        val presses = mutableListOf<EvenStevenEvent.Press-ish>()
        val texts = mutableListOf<TextCall>()
        val dispatches = mutableListOf<EvenStevenEvent>()
        val dispatcherEnabled = mutableListOf<Boolean>()

        override fun press(
            tag: String,
            before: String?,
            after: String?,
            key: String?,
            screen: String,
        ): EvenStevenEvent? {
            presses.add(PressCall(tag, before, after, key, screen))
            return null
        }

        override fun text(kind: String, text: String, screen: String): EvenStevenEvent? {
            texts.add(TextCall(kind, text, screen))
            return null
        }

        override val dispatcher: EvenStevenEventDispatcher =
            EvenStevenEventDispatcher(
                sink = EvenStevenEventSink { dispatches.add(it) },
                enabled = true,
            )

        data class PressCall(val tag: String, val before: String?, val after: String?, val key: String?, val screen: String)
        data class TextCall(val kind: String, val text: String, val screen: String)
    }
}
