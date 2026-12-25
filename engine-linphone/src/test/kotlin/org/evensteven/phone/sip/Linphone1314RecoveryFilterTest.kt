package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.linphone.core.RegistrationState as LinRegState

/**
 * #1314 recovery-filter seam table test (really-broken recovery with and
 * without a call): Ok never owes recovery; Failed/Cleared always owe it, even
 * while an in-dialog call update is unanswered; still-trying lines
 * (Progress/Refreshing) owe recovery only when no call update is open.
 */
class Linphone1314RecoveryFilterTest {

    private fun owed(state: LinRegState?, updateOpen: Boolean) = networkRecoveryOwed(state, updateOpen)

    @Test
    fun okNeverOwesRecovery() {
        assertFalse(owed(LinRegState.Ok, updateOpen = false))
        assertFalse(owed(LinRegState.Ok, updateOpen = true))
    }

    @Test
    fun reallyBrokenOwesRecoveryWithAndWithoutCall() {
        for (state in listOf(LinRegState.Failed, LinRegState.Cleared)) {
            assertTrue("$state without call", owed(state, updateOpen = false))
            assertTrue("$state with call update open", owed(state, updateOpen = true))
        }
    }

    @Test
    fun stillTryingOwesRecoveryOnlyWithoutCallUpdateOpen() {
        for (state in listOf(LinRegState.Progress, LinRegState.Refreshing)) {
            assertTrue("$state without call", owed(state, updateOpen = false))
            assertFalse("$state with call update open must not reconnect", owed(state, updateOpen = true))
        }
    }

    @Test
    fun otherFailureishStatesStillOweRecovery() {
        for (state in listOf(LinRegState.None)) {
            assertTrue("$state without call", owed(state, updateOpen = false))
            assertTrue("$state with call update open", owed(state, updateOpen = true))
        }
    }

    @Test
    fun unreadableStateStaysOwed() {
        assertTrue(owed(null, updateOpen = false))
        assertTrue(owed(null, updateOpen = true))
    }

    @Test
    fun guardDecisionTableNeverRemovesAccountWhileCallRunning() {
        // Fix shape: with a call running the account is never removed.
        assertEquals(CallTimeAccountChange.PostponeUntilCallEnd, accountChangeUnderCall(liveCallOnAccount = true, reallyBroken = false))
        assertEquals(CallTimeAccountChange.InPlaceUpdate, accountChangeUnderCall(liveCallOnAccount = true, reallyBroken = true))
        assertEquals(CallTimeAccountChange.RemoveAndReadd, accountChangeUnderCall(liveCallOnAccount = false, reallyBroken = false))
        assertEquals(CallTimeAccountChange.RemoveAndReadd, accountChangeUnderCall(liveCallOnAccount = false, reallyBroken = true))
    }
}
