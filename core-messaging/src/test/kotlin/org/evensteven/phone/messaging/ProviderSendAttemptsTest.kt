package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #804: whatever breaks a provider send, its row does not stay SENDING. */
class ProviderSendAttemptsTest {
    private val rows = mutableMapOf("m1" to VoipMessageStatus.SENDING)
    private val details = mutableMapOf<String, String>()
    private val attempts = ProviderSendAttempts(rows::get) { id, status, detail ->
        rows[id] = status
        details[id] = detail
    }

    @Test
    fun `a throw before the port is asked is a failure with its reason`() {
        val result = attempts.run("m1") { error("picture unreadable") }
        assertTrue(result.isFailure)
        assertEquals(VoipMessageStatus.FAILED, rows["m1"])
        assertEquals("send_error", details["m1"])
    }

    @Test
    fun `a throw after the port is asked is not confirmed`() {
        attempts.run("m1") { handOver -> handOver(); error("storage") }
        assertEquals(VoipMessageStatus.UNKNOWN, rows["m1"])
        assertEquals("send_error", details["m1"])
    }

    @Test
    fun `an outcome already recorded is kept`() {
        attempts.run("m1") { handOver -> handOver(); rows["m1"] = VoipMessageStatus.SENT; error("late") }
        assertEquals(VoipMessageStatus.SENT, rows["m1"])
    }

    @Test
    fun `a clean run changes nothing`() {
        assertTrue(attempts.run("m1") { it() }.isSuccess)
        assertEquals(VoipMessageStatus.SENDING, rows["m1"])
    }

    @Test
    fun `a row left behind without a source ends as not confirmed`() {
        assertTrue(attempts.breakOff("m1", mayHaveLeft = true, ProviderSendAttempts.NO_SOURCE))
        assertEquals(VoipMessageStatus.UNKNOWN, rows["m1"])
        assertEquals("no_source", details["m1"])
        assertFalse(attempts.breakOff("gone", mayHaveLeft = true, ProviderSendAttempts.NO_SOURCE))
    }

    @Test
    fun `a queued row belongs to its own attempt until that begins`() {
        attempts.queued("m1")
        assertTrue(attempts.isWaiting("m1"))
        attempts.run("m1") { assertFalse(attempts.isWaiting("m1")) }.getOrThrow()
    }
}
