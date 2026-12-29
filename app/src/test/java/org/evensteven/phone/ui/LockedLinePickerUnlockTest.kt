package org.evensteven.phone.ui

import org.evensteven.phone.service.UnifiedCallCoordinator.SelectPhoneAccountRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #895: a SIM question waiting behind the lock screen asks to unlock; only a person cancelling ends the call. */
class LockedLinePickerUnlockTest {
    private var pending: SelectPhoneAccountRequest? = request("call")
    private var locked = true
    private var screenOn = false
    private var held = false
    private val asked = mutableListOf<(UnlockEnd) -> Unit>()
    private val dismissed = mutableListOf<SelectPhoneAccountRequest>()
    private val logged = mutableListOf<String>()
    private var now = 0L
    private val timers = mutableListOf<Pair<Long, () -> Unit>>()
    private val unlock = screen()

    private fun request(id: String) = SelectPhoneAccountRequest(id, "555", listOf("a", "b"), {}, {})

    /** One per activity instance; the request itself remembers that it was asked. */
    private fun screen() = LockedLinePickerUnlock(
        pending = { pending },
        isLocked = { locked },
        isScreenOn = { screenOn },
        holdScreen = { held = it },
        // As on a phone: with the screen held for the activity, asking lights it.
        requestUnlock = { asked += it; screenOn = true },
        later = { delay, action -> timers += (now + delay) to action },
        dismiss = { dismissed += it; pending = null },
        log = { logged += it },
    )

    private fun pass(ms: Long) {
        now += ms
        timers.filter { it.first <= now }.also { timers.removeAll(it) }.forEach { it.second() }
    }

    private fun screenGoesOff() { screenOn = false; unlock.onScreenOff() }

    private fun assertStillWaiting() {
        assertTrue(dismissed.isEmpty())
        assertEquals("call", pending?.callId)
        assertFalse("the screen must be given back", held)
    }

    @Test
    fun lockedPhone_holdsTheScreenAndAsks_oncePerRequest() {
        unlock.askIfNeeded()
        unlock.askIfNeeded()
        screen().askIfNeeded()
        assertEquals(1, asked.size)
        assertTrue(held)
        pending = request("next")
        unlock.askIfNeeded()
        assertEquals(2, asked.size)
    }

    @Test
    fun nothingHappensWithoutAQuestionOrWhenUnlocked() {
        locked = false
        unlock.askIfNeeded()
        locked = true
        pending = null
        unlock.askIfNeeded()
        assertTrue(asked.isEmpty())
        assertFalse(held)
    }

    @Test
    fun unlockedAfter15Seconds_screenWasHeldUntilThen_questionStays() {
        unlock.askIfNeeded()
        pass(15_000)
        assertTrue(held)
        asked.single()(UnlockEnd.UNLOCKED) // the lock state may lag behind
        pass(60_000)
        assertStillWaiting()
    }

    @Test
    fun screenIsHeldForALimitedTimeOnly() {
        unlock.askIfNeeded()
        pass(LockedLinePickerUnlock.SCREEN_HOLD_MS)
        assertStillWaiting()
    }

    @Test
    fun backAtTheUnlockRequest_endsTheCall() {
        unlock.askIfNeeded()
        val request = pending
        asked.single()(UnlockEnd.CANCELLED)
        assertFalse(held)
        pass(LockedLinePickerUnlock.CANCEL_SETTLE_MS)
        assertEquals(listOf(request), dismissed)
        assertTrue(logged.last().contains("person cancelled"))
    }

    @Test
    fun cancelReportedAfterTheScreenWentOff_keepsWaiting() {
        unlock.askIfNeeded()
        screenGoesOff()
        asked.single()(UnlockEnd.CANCELLED)
        pass(60_000)
        assertStillWaiting()
        assertTrue(logged.last().contains("screen went off"))
    }

    @Test
    fun cancelReportedJustBeforeTheScreenCountsAsOff_keepsWaiting() {
        unlock.askIfNeeded()
        asked.single()(UnlockEnd.CANCELLED)
        pass(200)
        screenOn = false // even if the screen-off broadcast is late
        pass(60_000)
        assertStillWaiting()
    }

    @Test
    fun powerButtonOffAndOnAgainBeforeTheCancelReport_keepsWaiting() {
        unlock.askIfNeeded()
        screenGoesOff()
        screenOn = true
        asked.single()(UnlockEnd.CANCELLED)
        pass(60_000)
        assertStillWaiting()
    }

    @Test
    fun afterTheDark_theScreenStaysDark_andALitScreenIsAskedAgain() {
        unlock.askIfNeeded()
        screenGoesOff()
        asked.single()(UnlockEnd.CANCELLED)
        pass(LockedLinePickerUnlock.CANCEL_SETTLE_MS)
        unlock.askIfNeeded()
        assertEquals("must not light the screen again by itself", 1, asked.size)
        screenOn = true
        unlock.askIfNeeded()
        assertEquals(2, asked.size)
        asked[1](UnlockEnd.CANCELLED)
        pass(LockedLinePickerUnlock.CANCEL_SETTLE_MS)
        assertEquals("Back at the second request still ends the call", 1, dismissed.size)
    }

    @Test
    fun unlockError_keepsWaiting() {
        unlock.askIfNeeded()
        asked.single()(UnlockEnd.ERROR)
        pass(60_000)
        assertStillWaiting()
        assertTrue(logged.last().contains("error"))
    }

    @Test
    fun cancelledBecauseUnlockedAnotherWay_keepsTheQuestion() {
        unlock.askIfNeeded()
        asked.single()(UnlockEnd.CANCELLED)
        locked = false
        pass(60_000)
        assertStillWaiting()
    }

    @Test
    fun callEndsByItself_givesTheScreenBack_andALateReportDoesNothing() {
        unlock.askIfNeeded()
        pending = null
        unlock.onRequestChanged()
        assertFalse(held)
        asked.single()(UnlockEnd.CANCELLED)
        pass(60_000)
        assertTrue(dismissed.isEmpty())
    }

    @Test
    fun oldRequestsReportAndTimer_doNotTouchANewRequest() {
        unlock.askIfNeeded()
        pass(20_000)
        pending = request("next")
        unlock.onRequestChanged()
        screenOn = true
        unlock.askIfNeeded()
        asked[0](UnlockEnd.CANCELLED)
        pass(15_000)
        assertTrue("the first request's limit must not end the second's", held)
        assertTrue(dismissed.isEmpty())
    }

    @Test
    fun activityDestroyedAfterACancelReport_callKeepsWaiting_andTheNextActivityAsks() {
        unlock.askIfNeeded()
        asked.single()(UnlockEnd.CANCELLED)
        unlock.onDestroy()
        pass(60_000)
        assertStillWaiting()
        val next = screen()
        next.askIfNeeded()
        assertEquals(2, asked.size)
        assertTrue(held)
        asked[0](UnlockEnd.CANCELLED) // a late report for the old activity
        pass(LockedLinePickerUnlock.CANCEL_SETTLE_MS)
        assertTrue(dismissed.isEmpty())
        asked[1](UnlockEnd.CANCELLED)
        pass(LockedLinePickerUnlock.CANCEL_SETTLE_MS)
        assertEquals("Back at the new request ends the call once", 1, dismissed.size)
    }

    @Test
    fun activityDestroyedBeforeAnyReport_givesTheScreenBack_callKeepsWaiting() {
        unlock.askIfNeeded()
        unlock.onDestroy()
        assertStillWaiting()
        asked.single()(UnlockEnd.CANCELLED)
        pass(60_000)
        assertStillWaiting()
    }

    @Test
    fun activityDestroyedInTheDark_theNextOneDoesNotLightTheScreen() {
        unlock.askIfNeeded()
        screenGoesOff()
        unlock.onDestroy()
        val next = screen()
        next.askIfNeeded()
        assertEquals(1, asked.size)
        screenOn = true
        next.askIfNeeded()
        assertEquals(2, asked.size)
    }
}
