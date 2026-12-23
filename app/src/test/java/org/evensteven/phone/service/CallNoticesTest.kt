package org.evensteven.phone.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #750: each refusal is shown once and never waits for a later call screen. */
class CallNoticesTest {

    private class Screen {
        val errors = MutableStateFlow<UnifiedCallCoordinator.StrictErrorState?>(null)
        val inCall = MutableStateFlow(false)
        val shown = mutableListOf<String>()

        fun refuse(message: String) {
            errors.value = UnifiedCallCoordinator.StrictErrorState(message)
        }
    }

    private fun relayTest(body: suspend Screen.(settle: suspend () -> Unit) -> Unit) = runBlocking {
        val screen = Screen()
        val relay = launch {
            CallNotices.relay(screen.errors, screen.inCall, { screen.errors.value = null }) { screen.shown += it }
        }
        val settle: suspend () -> Unit = { repeat(20) { yield() } }
        screen.body(settle)
        relay.cancel()
    }

    @Test
    fun refusalOutsideTheCallScreen_isShownOnceAndConsumed() = relayTest { settle ->
        refuse("line offline")
        settle()
        inCall.value = true
        settle()
        inCall.value = false
        settle()
        assertEquals(listOf("line offline"), shown)
        assertNull(errors.value)
    }

    @Test
    fun sameRefusalAgain_isShownAgain() = relayTest { settle ->
        refuse("line offline")
        settle()
        refuse("line offline")
        settle()
        assertEquals(listOf("line offline", "line offline"), shown)
    }

    @Test
    fun whileTheCallScreenShows_itsBannerOwnsTheNotice() = relayTest { settle ->
        inCall.value = true
        refuse("busy")
        settle()
        assertEquals(emptyList<String>(), shown)
        assertEquals("busy", errors.value?.message)
        // The screen closes with the notice still pending: show it now.
        inCall.value = false
        settle()
        assertEquals(listOf("busy"), shown)
        assertNull(errors.value)
    }

    @Test
    fun refusalTheDialpadConsumedFirst_isNotShownTwice() = relayTest { settle ->
        settle()
        refuse("inline")
        errors.value = null
        settle()
        assertEquals(emptyList<String>(), shown)
    }
}
