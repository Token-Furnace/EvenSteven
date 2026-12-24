package org.evensteven.phone.ui.seam

import org.evensteven.remotecontrol.EvenStevenEvent
import org.evensteven.remotecontrol.EvenStevenEventDispatcher
import org.evensteven.remotecontrol.EvenStevenEventSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #20 sink-seam exercises at the :ui boundary, driven ONLY through hand-written
 * fakes (no mocking library): the seam fake records emissions; every member
 * runs both branches (default screens vs explicit, optional press args present
 * vs absent, dispatcher enabled vs disabled), mirroring SeamFakesTest.
 */
class EvenStevenEventSinkSeamFakesTest {

    private data class PressCall(
        val tag: String,
        val before: String?,
        val after: String?,
        val key: String?,
        val screen: String,
    )

    private data class TextCall(val kind: String, val text: String, val screen: String)

    private class RecordingSink : EvenStevenEventSinkSeam {
        val presses = mutableListOf<PressCall>()
        val texts = mutableListOf<TextCall>()
        val dispatched = mutableListOf<EvenStevenEvent>()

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
                sink = EvenStevenEventSink { dispatched.add(it) },
                enabled = true,
            )
    }

    // ---------- press ----------

    @Test
    fun press_defaultScreenBranchIsIncall() {
        val fake = RecordingSink()
        fake.press("incall_tag")
        assertEquals(1, fake.presses.size)
        assertEquals(PressCall("incall_tag", null, null, null, "incall"), fake.presses.single())
    }

    @Test
    fun press_explicitScreenBranchOverridesDefault() {
        val fake = RecordingSink()
        fake.press("other_tag", screen = "settings")
        assertEquals(PressCall("other_tag", null, null, null, "settings"), fake.presses.single())
    }

    @Test
    fun press_optionalArgsBranchCarriesVerbatim() {
        val fake = RecordingSink()
        fake.press("t", before = "before-x", after = "after-x", key = "key-x")
        assertEquals(PressCall("t", "before-x", "after-x", "key-x", "incall"), fake.presses.single())
    }

    @Test
    fun press_nullOptionalsBranchStaysNull() {
        val fake = RecordingSink()
        fake.press("t", before = null, after = null, key = null)
        assertEquals(PressCall("t", null, null, null, "incall"), fake.presses.single())
    }

    // ---------- text ----------

    @Test
    fun text_defaultScreenBranchIsApp() {
        val fake = RecordingSink()
        fake.text(kind = "toast", text = "hello")
        assertEquals(TextCall("toast", "hello", "app"), fake.texts.single())
    }

    @Test
    fun text_explicitScreenBranchOverridesDefault() {
        val fake = RecordingSink()
        fake.text(kind = "status_line", text = "Active", screen = "incall")
        assertEquals(TextCall("status_line", "Active", "incall"), fake.texts.single())
    }

    @Test
    fun text_kindAndTextBranchesVerbatim() {
        val fake = RecordingSink()
        fake.text(kind = "dialog", text = "title: body")
        assertEquals(TextCall("dialog", "title: body", "app"), fake.texts.single())
    }

    // ---------- dispatcher ----------

    @Test
    fun dispatcher_enabledBranchEmitsVerbatim() {
        val fake = RecordingSink()
        val event = fake.dispatcher.press(tag = "incall_dtmf_key", screen = "incall", key = "DTMF")
        assertNotNull(event)
        assertEquals(1, fake.dispatched.size)
        val emitted = fake.dispatched.single()
        assertTrue(emitted is EvenStevenEvent.Press)
        emitted as EvenStevenEvent.Press
        assertEquals("incall_dtmf_key", emitted.tag)
    }

    @Test
    fun dispatcher_disabledBranchDrops() {
        val sink = RecordingSink()
        val off = EvenStevenEventDispatcher(
            sink = EvenStevenEventSink { sink.dispatched.add(it) },
            enabled = false,
        )
        assertNull(off.press(tag = "t", screen = "incall"))
        assertNull(off.text(kind = "toast", text = "x", screen = "app"))
        assertTrue(sink.dispatched.isEmpty())
    }

    @Test
    fun dispatcher_textMemberBranchVerbatimKind() {
        val fake = RecordingSink()
        fake.dispatcher.text(kind = "status_line", text = "On hold", screen = "incall")
        assertEquals(1, fake.dispatched.size)
        val emitted = fake.dispatched.single()
        assertTrue(emitted is EvenStevenEvent.Text)
        emitted as EvenStevenEvent.Text
        assertEquals("status_line", emitted.kind)
        assertEquals("On hold", emitted.text)
    }

    @Test
    fun dispatcher_pressDisabledByFlagBranchReturnsNull() {
        val sink = RecordingSink()
        val off = EvenStevenEventDispatcher(
            sink = EvenStevenEventSink { sink.dispatched.add(it) },
            enabled = false,
        )
        off.enabled = false
        assertNull(off.emit(EvenStevenEvent.Press(tMono = 0L, tWall = 0L, screen = null, tag = "t")))
        assertTrue(sink.dispatched.isEmpty())
        off.enabled = true
        assertNotNull(off.emit(EvenStevenEvent.Press(tMono = 0L, tWall = 0L, screen = null, tag = "t")))
        assertFalse(sink.dispatched.isEmpty())
    }
}
