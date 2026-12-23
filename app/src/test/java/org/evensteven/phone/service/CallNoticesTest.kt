package org.evensteven.phone.service

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.evensteven.phone.sip.CauseChain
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

    // #833: failed calls that no screen of ours is showing.

    private class Failures {
        val failures = MutableStateFlow<CauseChain?>(null)
        val mainScreens = MutableStateFlow(0)
        val inCall = MutableStateFlow(false)
        val shown = mutableListOf<Int?>()
        var displayOn = true

        fun fail(sipStatus: Int) {
            failures.value = CauseChain(sipStatus = sipStatus)
        }
    }

    private fun failureTest(body: suspend Failures.(settle: suspend () -> Unit) -> Unit) = runBlocking {
        val screen = Failures()
        val relay = launch {
            CallNotices.relayFailures(
                failures = screen.failures,
                mainScreens = screen.mainScreens,
                callScreenVisible = screen.inCall,
                displayOn = { screen.displayOn },
                consume = { screen.failures.value = null },
                show = { screen.shown += it.sipStatus },
                settleMs = 40,
            )
        }
        val settle: suspend () -> Unit = { delay(400) }
        screen.body(settle)
        relay.cancel()
    }

    @Test
    fun rejectedCallFromAnotherApp_isShownOnceAfterTheCallScreenCloses() = failureTest { settle ->
        inCall.value = true
        fail(486)
        settle()
        assertEquals(emptyList<Int?>(), shown)
        inCall.value = false
        settle()
        assertEquals(listOf<Int?>(486), shown)
        assertNull(failures.value)
        // Nothing is left for the next screen to show again.
        mainScreens.value = 1
        settle()
        assertEquals(listOf<Int?>(486), shown)
    }

    @Test
    fun simFailureWithNoScreen_isShown() = failureTest { settle ->
        failures.value = CauseChain(telecomCode = 1, telecomLabel = "No service") // DisconnectCause.ERROR
        settle()
        assertEquals(1, shown.size)
        assertNull(failures.value)
    }

    @Test
    fun callScreenClosingOntoTheMainScreen_leavesTheDialogAlone() = failureTest { settle ->
        inCall.value = true
        fail(603)
        yield()
        inCall.value = false
        yield()
        mainScreens.value = 1
        settle()
        assertEquals(emptyList<Int?>(), shown)
        assertEquals(603, failures.value?.sipStatus)
        // Leaving with the dialog still open does not repeat it as a notice.
        mainScreens.value = 0
        settle()
        assertEquals(emptyList<Int?>(), shown)
        // A later failure is a new one.
        fail(480)
        settle()
        assertEquals(listOf<Int?>(480), shown)
    }

    @Test
    fun darkDisplay_keepsTheFailureUntilItCanBeSeen() = failureTest { settle ->
        displayOn = false
        fail(486)
        settle()
        assertEquals(emptyList<Int?>(), shown)
        assertEquals(486, failures.value?.sipStatus)
        displayOn = true
        settle()
        assertEquals(listOf<Int?>(486), shown)
    }

    @Test
    fun ownHangup_isNotShown() = failureTest { settle ->
        failures.value = CauseChain(telecomCode = 2) // DisconnectCause.LOCAL
        settle()
        assertEquals(emptyList<Int?>(), shown)
    }
}
