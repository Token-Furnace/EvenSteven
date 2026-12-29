package org.evensteven.phone.voicemail

import org.junit.Assert.assertEquals
import org.junit.Test

/** The activation text goes out on the SIM of the notice the user read, once, or not at all. */
class VoicemailTurnOnTest {
    private val telus = VoicemailCarrier("7723", "Activate", "Deactivate")
    private var phase = VoicemailPhase.OFF
    private val texts = mutableListOf<Int>()

    private fun tap(reviewed: Int, vararg sims: Int) = firstActivation(reviewed, phase, sims.map { it to telus }) { subId, _ ->
        texts += subId
        phase = VoicemailPhase.WAITING_FOR_CARRIER
    }

    @Test
    fun aDoubleTapSendsOneText() {
        tap(7, 7)
        tap(7, 7)
        assertEquals(listOf(7), texts)
    }

    @Test
    fun theChosenSimIsUsedNotTheFirst() {
        tap(8, 7, 8)
        assertEquals(listOf(8), texts)
    }

    @Test
    fun aSimChangedAfterTheNoticeSendsNothing() {
        tap(7, 8)
        tap(7)
        assertEquals(emptyList<Int>(), texts)
    }

    /** The SIMs are looked at when the cleanup is over, not when the user tapped. */
    @Test
    fun simsThatChangeDuringTheCleanupAreSeen() {
        for ((after, sent) in listOf(listOf(8) to emptyList(), listOf(8, 7) to listOf(7))) {
            val worker = ArrayDeque<() -> Unit>()
            val gate = CleanupGate { worker.addLast(it) }
            var sims = listOf(7)
            phase = VoicemailPhase.OFF
            texts.clear()
            gate.cleanUp { phase = VoicemailPhase.OFF }
            repeat(2) { gate.whenClean { tap(7, *sims.toIntArray()) } }
            sims = after
            while (worker.isNotEmpty()) worker.removeFirst()()
            assertEquals("after $after", sent, texts)
        }
    }
}
