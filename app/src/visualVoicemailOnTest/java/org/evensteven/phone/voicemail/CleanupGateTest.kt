package org.evensteven.phone.voicemail

import org.junit.Assert.assertEquals
import org.junit.Test

class CleanupGateTest {
    private val worker = ArrayDeque<() -> Unit>()
    private val gate = CleanupGate { worker.addLast(it) }
    private var state = "messages"
    private var texts = 0

    private fun turnOff() {
        state = "off, old messages"
        gate.cleanUp { state = "off" }
    }

    private fun turnOn() = gate.whenClean {
        texts++
        state = "waiting"
    }

    private fun runWorker() {
        while (worker.isNotEmpty()) worker.removeFirst()()
    }

    @Test
    fun turningOnBeforeTheCleanupIsKeptAndSendsOnce() {
        turnOff()
        turnOn()
        turnOn()
        assertEquals(0, texts)
        runWorker()
        assertEquals("waiting", state)
        assertEquals(1, texts)
    }

    @Test
    fun withoutACleanupItStartsAtOnce() {
        turnOn()
        assertEquals("waiting", state)
        turnOff()
        runWorker()
        assertEquals("off", state)
        turnOn()
        assertEquals("waiting", state)
        assertEquals(2, texts)
    }

    @Test
    fun aFailedCleanupDoesNotBlockTheNextStart() {
        gate.cleanUp { error("disk") }
        runCatching { runWorker() }
        turnOn()
        assertEquals("waiting", state)
    }
}
