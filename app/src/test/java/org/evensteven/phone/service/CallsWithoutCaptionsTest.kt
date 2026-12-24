package org.evensteven.phone.service

import org.evensteven.phone.model.NoCaptionsReason
import org.junit.Assert.assertEquals
import org.junit.Test

class CallsWithoutCaptionsTest {
    private val calls = CallsWithoutCaptions()

    @Test
    fun `a second call says that the held call uses the captions`() {
        calls.onNoEngine("second", captioning = setOf("first", "second"))
        assertEquals(mapOf("second" to NoCaptionsReason.USED_BY_HELD_CALL), calls.reasons.value)
    }

    @Test
    fun `a single call without an engine points to the settings`() {
        calls.onNoEngine("first", captioning = setOf("first"))
        assertEquals(mapOf("first" to NoCaptionsReason.NO_ENGINE), calls.reasons.value)
    }

    @Test
    fun `another call without captions does not count as using them`() {
        calls.onNoEngine("first", captioning = setOf("first"))
        calls.onNoEngine("second", captioning = setOf("first", "second"))
        assertEquals(NoCaptionsReason.NO_ENGINE, calls.reasons.value["second"])
    }

    @Test
    fun `when the held call ends the second call no longer blames it`() {
        calls.onNoEngine("second", captioning = setOf("first", "second"))
        calls.onEnded("first", captioning = setOf("second"))
        assertEquals(mapOf("second" to NoCaptionsReason.NONE_THIS_CALL), calls.reasons.value)
    }

    @Test
    fun `the reason stays while a third call still uses the captions`() {
        calls.onNoEngine("second", captioning = setOf("first", "second"))
        calls.onEnded("other", captioning = setOf("first", "second"))
        assertEquals(NoCaptionsReason.USED_BY_HELD_CALL, calls.reasons.value["second"])
    }

    @Test
    fun `nothing is left after the call ends or gets captions`() {
        calls.onNoEngine("a", captioning = setOf("a"))
        calls.onNoEngine("b", captioning = setOf("b"))
        calls.onEnded("a", captioning = emptySet())
        calls.onCaptions("b")
        assertEquals(emptyMap<String, NoCaptionsReason>(), calls.reasons.value)
    }
}
