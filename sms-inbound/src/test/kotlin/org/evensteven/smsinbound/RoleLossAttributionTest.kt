package org.evensteven.smsinbound

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoleLossAttributionTest {

    @Test
    fun roleHeldFalseLogsExactlyOneCategoryLineNoPayload() {
        val logs = mutableListOf<String>()
        val state = InboundAssembly.initial().copy(roleHeld = false)

        val result = InboundAssembly.onPart(
            state = state,
            part = IncomingPart(1, "+15550001111", 7, 0, 1, "secret-body", 100L),
            now = 100L,
            log = { logs += it },
        )

        assertEquals(PartOutcome.ABORTED, result.outcome)
        assertEquals(listOf("ROLE_LOST category=inbound_assembly"), logs)
        assertNoSensitiveContent(logs)
    }

    @Test
    fun happyPathLogsNothing() {
        val logs = mutableListOf<String>()
        val state = InboundAssembly.initial()

        val result = InboundAssembly.onPart(
            state = state,
            part = IncomingPart(1, "+15550001111", 7, 0, 1, "hello", 100L),
            now = 100L,
            log = { logs += it },
        )

        assertEquals(PartOutcome.ACCEPTED, result.outcome)
        assertTrue("happy path must not log", logs.isEmpty())
    }

    @Test
    fun roleLostAfterOnRoleLostLogsCategoryOnly() {
        val logs = mutableListOf<String>()
        val lost = InboundAssembly.onRoleLost(InboundAssembly.initial())

        val result = InboundAssembly.onPart(
            state = lost,
            part = IncomingPart(1, "+15550001111", 7, 0, 1, "secret-body", 100L),
            now = 100L,
            log = { logs += it },
        )

        assertEquals(PartOutcome.ABORTED, result.outcome)
        assertEquals(listOf("ROLE_LOST category=inbound_assembly"), logs)
        assertNoSensitiveContent(logs)
    }

    @Test
    fun throwingLoggerDoesNotEscapeAndAbortIsUnchanged() {
        val state = InboundAssembly.initial().copy(roleHeld = false)

        val result = InboundAssembly.onPart(
            state = state,
            part = IncomingPart(1, "+15550001111", 7, 0, 1, "secret-body", 100L),
            now = 100L,
            log = { throw IllegalStateException("logger failed") },
        )

        assertEquals(PartOutcome.ABORTED, result.outcome)
        assertEquals(state, result.state)
    }

    private fun assertNoSensitiveContent(lines: List<String>) {
        val joined = lines.joinToString("\n")
        listOf("+1555", "5551234", "hello", "secret", "body=").forEach { sentinel ->
            assertFalse("log leaked sentinel '$sentinel': $joined", joined.contains(sentinel))
        }
    }
}
