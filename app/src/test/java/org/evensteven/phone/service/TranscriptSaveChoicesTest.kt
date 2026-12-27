package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A CPU-route transcript is kept only on request; other calls keep theirs (#834). */
class TranscriptSaveChoicesTest {

    private val choices = TranscriptSaveChoices()

    @Test
    fun aCallThatMustAskAndDidNotLosesItsText() {
        choices.begin("a")
        assertNull(choices.end("a", "text"))
        assertEquals(emptyMap<String, Boolean>(), choices.choices.value)
    }

    @Test
    fun askingKeepsItForThatCallOnly() {
        choices.begin("a")
        choices.begin("b")
        choices.ask("a")
        assertEquals("text", choices.end("a", "text"))
        assertNull(choices.end("b", "text"))
    }

    @Test
    fun aCallThatNeverHadToAskKeepsIt() {
        choices.ask("npu")
        assertEquals("text", choices.end("npu", "text"))
    }
}
