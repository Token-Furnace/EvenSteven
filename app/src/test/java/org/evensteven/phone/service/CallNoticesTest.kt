package org.evensteven.phone.service

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.evensteven.phone.sip.CauseChain
import org.evensteven.phone.sip.pendingFailureAfter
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
        var canShow = true
        val callLive = MutableStateFlow(false)
        val banner = MutableStateFlow<CauseChain?>(null)

        fun fail(sipStatus: Int) {
            end(CauseChain(sipStatus = sipStatus))
        }

        /** Any call end, stored the way the coordinator stores it. */
        fun end(chain: CauseChain) {
            failures.value = pendingFailureAfter(failures.value, chain)
        }
    }

    private fun failureTest(body: suspend Failures.(settle: suspend () -> Unit) -> Unit) = runBlocking {
        val screen = Failures()
        val relay = launch {
            CallNotices.relayFailures(
                failures = screen.failures,
                mainScreens = screen.mainScreens,
                callScreenVisible = screen.inCall,
                callLive = screen.callLive,
                callScreenBanner = screen.banner,
                canShow = { screen.canShow },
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
    fun missedCallWhileAFailureWaits_doesNotLoseIt() = failureTest { settle ->
        canShow = false
        fail(486)
        settle()
        end(CauseChain(telecomCode = 5, isIncoming = true, neverConnected = true)) // DisconnectCause.MISSED
        settle()
        assertEquals(486, failures.value?.sipStatus)
        canShow = true
        settle()
        assertEquals(listOf<Int?>(486), shown)
        assertNull(failures.value)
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
    fun darkOrLockedDisplay_keepsTheFailureUntilItCanBeSeen() = failureTest { settle ->
        canShow = false
        fail(486)
        settle()
        assertEquals(emptyList<Int?>(), shown)
        assertEquals(486, failures.value?.sipStatus)
        canShow = true
        settle()
        assertEquals(listOf<Int?>(486), shown)
    }

    @Test
    fun noticeThatCannotShow_isLeftForTheMainScreen() = failureTest { settle ->
        canShow = false
        fail(486)
        settle()
        mainScreens.value = 1
        settle()
        assertEquals(emptyList<Int?>(), shown)
        assertEquals(486, failures.value?.sipStatus)
    }

    @Test
    fun secondLegFailureSeenOnTheCallScreen_isNotRepeatedOnLeavingIt() = failureTest { settle ->
        callLive.value = true
        inCall.value = true
        fail(486)
        banner.value = failures.value
        settle()
        inCall.value = false
        settle()
        assertEquals(emptyList<Int?>(), shown)
        assertEquals(486, failures.value?.sipStatus)
    }

    @Test
    fun failureHeldBackWhileACallRings_isShownOnLeavingTheCallScreen() = failureTest { settle ->
        callLive.value = true
        inCall.value = true
        fail(486)
        settle()
        inCall.value = false
        settle()
        assertEquals(listOf<Int?>(486), shown)
    }

    @Test
    fun failureHeldBackOnTheMainScreenDuringACall_isShownOnLeavingIt() = failureTest { settle ->
        callLive.value = true
        mainScreens.value = 1
        fail(486)
        settle()
        assertEquals(emptyList<Int?>(), shown)
        mainScreens.value = 0
        settle()
        assertEquals(listOf<Int?>(486), shown)
    }

    @Test
    fun failureHeldBackOnTheMainScreen_isTheDialogsOnceTheCallEnds() = failureTest { settle ->
        callLive.value = true
        mainScreens.value = 1
        fail(486)
        settle()
        callLive.value = false
        settle()
        mainScreens.value = 0
        settle()
        assertEquals(emptyList<Int?>(), shown)
        assertEquals(486, failures.value?.sipStatus)
    }

    @Test
    fun secondLegFailureWithNoScreen_isShown() = failureTest { settle ->
        callLive.value = true
        fail(486)
        settle()
        assertEquals(listOf<Int?>(486), shown)
    }

    @Test
    fun ownHangup_isNotShown() = failureTest { settle ->
        failures.value = CauseChain(telecomCode = 2) // DisconnectCause.LOCAL
        settle()
        assertEquals(emptyList<Int?>(), shown)
    }

    @Test
    fun locked486FailureToastsOnceOnUnlockWhenNoScreenOpens() = failureTest { settle ->
        inCall.value = true
        fail(486)
        settle()
        assertEquals(emptyList<Int?>(), shown)
        inCall.value = false
        canShow = false
        settle()
        assertEquals(emptyList<Int?>(), shown)
        assertEquals(486, failures.value?.sipStatus)
        canShow = true
        settle()
        assertEquals(listOf<Int?>(486), shown)
        assertNull(failures.value)
    }
}
