package org.evensteven.phone.ui

import org.evensteven.phone.service.UnifiedCallCoordinator.SelectPhoneAccountRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #895: a SIM question waiting behind the lock screen asks to unlock, once, and fails closed. */
class LockedLinePickerUnlockTest {
    private var pending: SelectPhoneAccountRequest? = request()
    private var locked = true
    private val events = mutableListOf<String>()
    private val asked = mutableListOf<(Boolean) -> Unit>()

    private fun request() = SelectPhoneAccountRequest("call", "555", listOf("a", "b"), {}, {})

    /** One per activity instance; the request itself remembers that it was asked. */
    private fun screen() = LockedLinePickerUnlock(
        pending = { pending },
        isLocked = { locked },
        setTurnScreenOn = { events += "screen $it" },
        requestUnlock = { events += "ask"; asked += it },
        dismiss = { events += "dismiss"; assertTrue(it === pending) },
    )

    @Test
    fun lockedPhone_turnsScreenOnThenAsks_oncePerRequest() {
        screen().run { askIfNeeded(); askIfNeeded() }
        screen().askIfNeeded()
        assertEquals(listOf("screen true", "ask"), events)
        pending = request()
        screen().askIfNeeded()
        assertEquals(2, asked.size)
    }

    @Test
    fun nothingHappensWithoutAQuestionOrWhenUnlocked() {
        locked = false
        screen().askIfNeeded()
        locked = true
        pending = null
        screen().askIfNeeded()
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun unlocked_keepsTheQuestion_evenIfTheLockStateLagsBehind() {
        screen().askIfNeeded()
        asked.single()(true)
        assertEquals(listOf("screen true", "ask", "screen false"), events)
    }

    @Test
    fun cancelledOrFailed_endsTheCall() {
        screen().askIfNeeded()
        asked.single()(false)
        assertEquals(listOf("screen true", "ask", "screen false", "dismiss"), events)
    }

    @Test
    fun failedBecauseAlreadyUnlocked_keepsTheQuestion() {
        screen().askIfNeeded()
        locked = false
        asked.single()(false)
        assertEquals(listOf("screen true", "ask", "screen false"), events)
    }
}
