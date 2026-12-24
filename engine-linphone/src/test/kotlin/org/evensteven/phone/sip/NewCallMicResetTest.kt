package org.evensteven.phone.sip

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** #845: a mute must not carry into the next call. */
class NewCallMicResetTest {
    @Test
    fun `a mute left by an ended call is cleared for the next call`() {
        assertTrue(needsMicReset("b", setOf("b"), micEnabled = false))
    }

    @Test
    fun `the mute of a call that still exists is kept`() {
        assertFalse(needsMicReset("b", setOf("a", "b"), micEnabled = false))
    }

    @Test
    fun `an enabled microphone is left alone`() {
        assertFalse(needsMicReset("b", setOf("b"), micEnabled = true))
    }

    /** The engine needs the SDK, so the two call sites are checked in the source. */
    @Test
    fun `an outgoing and an answered call both check the microphone`() {
        val engine = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()
        val dial = engine.substringAfter("calls[key] = it\n").substringBefore("attachCallListener(key, it)")
        assertTrue(dial.contains("resetMicForNewCall(key)"))
        val answer = engine.substringAfter("override fun answer(key: String").substringBefore("params.isAudioEnabled")
        assertTrue(answer.contains("resetMicForNewCall(key)"))
    }

    @Test
    fun `stale ended key does not suppress reset for next call`() {
        // live keys exclude ended "a"; only "b" is live.
        val liveKeys = setOf("a", "b") - setOf("a")
        assertTrue(needsMicReset("b", liveKeys, micEnabled = false))
        assertTrue(shouldResetMicForNewCall("b", liveKeys, micEnabled = false, muteRequestedForKeys = emptySet()))
    }

    @Test
    fun `deliberate mute of incoming call survives answer reset logic`() {
        val liveKeys = setOf("k")
        assertFalse(
            shouldResetMicForNewCall(
                "k",
                liveKeys,
                micEnabled = false,
                muteRequestedForKeys = setOf("k"),
            )
        )
    }

    @Test
    fun `new call after ended muted call resets when mute was not requested for it`() {
        // old call "a" was muted then ended; mute request recorded for "a" only.
        val liveKeys = setOf("b") // "a" ended and excluded
        assertTrue(
            shouldResetMicForNewCall(
                "b",
                liveKeys,
                micEnabled = false,
                muteRequestedForKeys = setOf("a"),
            )
        )
    }

    @Test
    fun `enabled mic is not reset even without mute request`() {
        assertFalse(shouldResetMicForNewCall("b", setOf("b"), micEnabled = true, muteRequestedForKeys = emptySet()))
    }
}
