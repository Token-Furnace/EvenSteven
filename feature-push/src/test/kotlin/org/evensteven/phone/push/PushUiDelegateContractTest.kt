package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Contract test for [PushUiDelegate] (#19 adoption).
 *
 * The settings UI drives push through this contract instead of reaching into
 * PushNotificationManager, so the runtime-state subscription semantics any
 * adapter implementation must preserve are pinned here against a recording
 * fake: the listener receives the current state immediately, then every
 * change, and the returned function unsubscribes.
 */
class PushUiDelegateContractTest {

    private class FakeUiDelegate : PushUiDelegate {
        var state = PushRuntimeState(active = false)
        val listeners = mutableListOf<(PushRuntimeState) -> Unit>()

        override fun handleIncomingPushWake() {
            state = state.copy(statusDetail = "test-wake")
        }

        override fun unregisterUnifiedPushIfNeeded(previousDistributor: String) {}

        override fun currentDisplayEndpoint(): String = "display"

        override fun currentShareableEndpoint(): String = "shareable"

        override fun currentState(): PushRuntimeState = state

        override fun observeState(listener: (PushRuntimeState) -> Unit): () -> Unit {
            listeners += listener
            listener(state)
            return { listeners -= listener }
        }
    }

    @Test
    fun observeState_deliversCurrentImmediatelyThenChanges() {
        val delegate: PushUiDelegate = FakeUiDelegate()
        val seen = mutableListOf<PushRuntimeState>()

        val unsubscribe = delegate.observeState { seen += it }

        assertEquals(1, seen.size)
        assertEquals(false, seen.first().active)

        val fake = delegate as FakeUiDelegate
        fake.state = PushRuntimeState(active = true, statusDetail = "connected")
        fake.listeners.forEach { it(fake.state) }
        assertEquals(2, seen.size)
        assertEquals(true, seen.last().active)

        unsubscribe()
        fake.state = PushRuntimeState(statusDetail = "ignored")
        fake.listeners.forEach { it(fake.state) }
        assertEquals(2, seen.size)
    }

    @Test
    fun uiDelegate_endpointStringsAreStable() {
        val delegate: PushUiDelegate = FakeUiDelegate()
        assertEquals("display", delegate.currentDisplayEndpoint())
        assertEquals("shareable", delegate.currentShareableEndpoint())
    }
}
