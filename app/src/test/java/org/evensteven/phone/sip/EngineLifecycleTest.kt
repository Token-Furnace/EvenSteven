package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins issue #46 fix A: the pure lifecycle table.
 * CREATED -> RUNNING on first sync, RUNNING -> CLOSED on shutdown,
 * CLOSED terminal (shutdown idempotent, everything else refused),
 * removeAll legal only in RUNNING and stays RUNNING.
 */
class EngineLifecycleTest {

    @Test
    fun transitionTableIsExactlyTheThreeStateChanges() {
        val allowed = setOf(
            EngineLifecycleState.CREATED to EngineLifecycleState.RUNNING,
            EngineLifecycleState.CREATED to EngineLifecycleState.CLOSED,
            EngineLifecycleState.RUNNING to EngineLifecycleState.CLOSED,
        )
        for (from in EngineLifecycleState.entries) {
            for (to in EngineLifecycleState.entries) {
                assertEquals(
                    "canTransition($from, $to)",
                    (from to to) in allowed,
                    EngineLifecycle.canTransition(from, to),
                )
            }
        }
    }

    @Test
    fun closedIsTerminalNoTransitionOut() {
        for (to in EngineLifecycleState.entries) {
            assertFalse(
                "CLOSED -> $to must be refused",
                EngineLifecycle.canTransition(EngineLifecycleState.CLOSED, to),
            )
        }
    }

    @Test
    fun allowedOpTableForEveryStateAndOp() {
        // expected[state][op]
        val expected = mapOf(
            EngineLifecycleState.CREATED to mapOf(
                EngineLifecycleOp.SYNC_ACCOUNTS to true,
                EngineLifecycleOp.REMOVE_ALL to false,
                EngineLifecycleOp.SHUTDOWN to true,
                EngineLifecycleOp.CALL_OPS to false,
                EngineLifecycleOp.REGISTRATION_CALLBACKS to false,
                EngineLifecycleOp.PORT_DIRECT_OPS to true,
            ),
            EngineLifecycleState.RUNNING to EngineLifecycleOp.entries.associateWith { true },
            EngineLifecycleState.CLOSED to mapOf(
                EngineLifecycleOp.SYNC_ACCOUNTS to false,
                EngineLifecycleOp.REMOVE_ALL to false,
                EngineLifecycleOp.SHUTDOWN to true,
                EngineLifecycleOp.CALL_OPS to false,
                EngineLifecycleOp.REGISTRATION_CALLBACKS to false,
                EngineLifecycleOp.PORT_DIRECT_OPS to false,
            ),
        )
        for (state in EngineLifecycleState.entries) {
            for (op in EngineLifecycleOp.entries) {
                assertEquals(
                    "allowsOp($state, $op)",
                    expected.getValue(state).getValue(op),
                    EngineLifecycle.allowsOp(state, op),
                )
            }
        }
    }

    @Test
    fun shutdownIsIdempotentOpInClosed() {
        assertTrue(EngineLifecycle.allowsOp(EngineLifecycleState.CLOSED, EngineLifecycleOp.SHUTDOWN))
        assertEquals(
            EngineLifecycleState.CLOSED,
            EngineLifecycle.afterOp(EngineLifecycleState.CLOSED, EngineLifecycleOp.SHUTDOWN),
        )
    }

    @Test
    fun removeAllOnlyInRunningAndStaysRunning() {
        assertEquals(
            EngineLifecycleState.RUNNING,
            EngineLifecycle.afterOp(EngineLifecycleState.RUNNING, EngineLifecycleOp.REMOVE_ALL),
        )
        assertNull(EngineLifecycle.afterOp(EngineLifecycleState.CREATED, EngineLifecycleOp.REMOVE_ALL))
        assertNull(EngineLifecycle.afterOp(EngineLifecycleState.CLOSED, EngineLifecycleOp.REMOVE_ALL))
    }

    @Test
    fun firstSyncMovesCreatedToRunningLaterSyncStaysRunning() {
        assertEquals(
            EngineLifecycleState.RUNNING,
            EngineLifecycle.afterOp(EngineLifecycleState.CREATED, EngineLifecycleOp.SYNC_ACCOUNTS),
        )
        assertEquals(
            EngineLifecycleState.RUNNING,
            EngineLifecycle.afterOp(EngineLifecycleState.RUNNING, EngineLifecycleOp.SYNC_ACCOUNTS),
        )
        assertNull(EngineLifecycle.afterOp(EngineLifecycleState.CLOSED, EngineLifecycleOp.SYNC_ACCOUNTS))
    }

    @Test
    fun shutdownMovesCreatedAndRunningToClosed() {
        assertEquals(
            EngineLifecycleState.CLOSED,
            EngineLifecycle.afterOp(EngineLifecycleState.CREATED, EngineLifecycleOp.SHUTDOWN),
        )
        assertEquals(
            EngineLifecycleState.CLOSED,
            EngineLifecycle.afterOp(EngineLifecycleState.RUNNING, EngineLifecycleOp.SHUTDOWN),
        )
        assertTrue(
            EngineLifecycle.canTransition(
                EngineLifecycleState.CREATED,
                EngineLifecycleState.CLOSED,
            )
        )
        assertTrue(
            EngineLifecycle.canTransition(
                EngineLifecycleState.RUNNING,
                EngineLifecycleState.CLOSED,
            )
        )
    }

    @Test
    fun callAndCallbackOpsRequireRunning() {
        for (op in listOf(EngineLifecycleOp.CALL_OPS, EngineLifecycleOp.REGISTRATION_CALLBACKS)) {
            assertNull("afterOp(CREATED, $op)", EngineLifecycle.afterOp(EngineLifecycleState.CREATED, op))
            assertEquals(
                EngineLifecycleState.RUNNING,
                EngineLifecycle.afterOp(EngineLifecycleState.RUNNING, op),
            )
            assertNull("afterOp(CLOSED, $op)", EngineLifecycle.afterOp(EngineLifecycleState.CLOSED, op))
        }
    }

    @Test
    fun portDirectOpsAllowedBeforeRunningRefusedWhenClosed() {
        // Codecs/routes are applied at construction, before the first sync.
        assertEquals(
            EngineLifecycleState.CREATED,
            EngineLifecycle.afterOp(EngineLifecycleState.CREATED, EngineLifecycleOp.PORT_DIRECT_OPS),
        )
        assertEquals(
            EngineLifecycleState.RUNNING,
            EngineLifecycle.afterOp(EngineLifecycleState.RUNNING, EngineLifecycleOp.PORT_DIRECT_OPS),
        )
        assertNull(EngineLifecycle.afterOp(EngineLifecycleState.CLOSED, EngineLifecycleOp.PORT_DIRECT_OPS))
    }
}
