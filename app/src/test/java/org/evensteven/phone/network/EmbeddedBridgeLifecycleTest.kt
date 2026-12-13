package org.evensteven.phone.network

import org.junit.Assert.*
import org.junit.Test

class EmbeddedBridgeLifecycleTest {
    private var enabled = false
    private val bridge = EmbeddedBridgeLifecycle { enabled }

    @Test fun disabledNeverTouchesNativeCode() {
        bridge.start { fail("disabled start") }
        bridge.shutdown { fail("cold shutdown") }
        assertFalse(bridge.isActive)
    }

    @Test fun enablingAloneDoesNotStartOrCreateCleanupWork() {
        enabled = true
        assertFalse(bridge.isActive)
        bridge.shutdown { fail("cold logout") }
    }

    @Test fun disablingStopsCallbacksButPreservesOneCleanup() {
        enabled = true
        bridge.start { assertTrue(bridge.isActive) }
        enabled = false
        assertFalse(bridge.isActive)
        var stops = 0
        repeat(2) { bridge.shutdown { stops++ } }
        assertEquals(1, stops)
        enabled = true
        assertFalse(bridge.isActive)
        bridge.start {}
        assertTrue(bridge.isActive)
    }

    @Test fun partialStartCanStillBeCleanedUp() {
        enabled = true
        assertThrows(IllegalStateException::class.java) { bridge.start { error("start") } }
        assertFalse(bridge.isActive)
        var cleaned = false
        bridge.shutdown { cleaned = true }
        assertTrue(cleaned)
        assertFalse(bridge.isActive)
    }

    @Test fun failedShutdownCanBeRetried() {
        enabled = true
        bridge.start {}
        enabled = false
        assertThrows(IllegalStateException::class.java) { bridge.shutdown { error("stop") } }
        enabled = true
        assertFalse(bridge.isActive)
        var retried = false
        bridge.shutdown { retried = true }
        assertTrue(retried)
    }
}
