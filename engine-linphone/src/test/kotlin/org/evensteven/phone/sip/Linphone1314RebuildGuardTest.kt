package org.evensteven.phone.sip

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.linphone.core.RegistrationState as LinRegState

/**
 * #1314 forced test tables: the planner-mandatory syncAccounts shape (no
 * remove/re-add while a call runs on the line) and the network-return recovery
 * filter. Pure seams [churnDeferredWhileCallRunning] and
 * [recoveryEligibleWhileUpdateOpen]; RED on clean main where the teardown
 * happens unconditionally (the helpers do not exist there).
 */
class Linphone1314RebuildGuardTest {

    @Test
    fun liveCallOnLineDefersRebuildWhateverTheDiff() {
        // relay-rotation-only diffs are covered, but so is every other diff:
        // while a call runs the line is never torn down
        assertTrue(churnDeferredWhileCallRunning(true, true, false))
    }

    @Test
    fun guardStaysOffWithoutLiveCallOrMissingLine() {
        assertFalse("no live call: rebuild runs", churnDeferredWhileCallRunning(true, false, false))
        assertFalse("line absent: rebuild runs", churnDeferredWhileCallRunning(false, true, false))
        assertFalse("no stored account: rebuild runs", churnDeferredWhileCallRunning(false, false, false))
    }

    @Test
    fun reallyBrokenLineStillRebuildsUnderLiveCall() {
        assertFalse(
            "a really broken line (Failed/Cleared) recovers even mid-call",
            churnDeferredWhileCallRunning(true, true, true)
        )
    }

    @Test
    fun recoveryKeepsFailedLinesAndSkipsStillTryingUnderOpenUpdate() {
        // Ok never needs recovery
        assertFalse(recoveryEligibleWhileUpdateOpen(LinRegState.Ok, true))
        assertFalse(recoveryEligibleWhileUpdateOpen(LinRegState.Ok, false))
        // Really broken Failed recovers with AND without a call (exception)
        assertTrue(recoveryEligibleWhileUpdateOpen(LinRegState.Failed, true))
        assertTrue(recoveryEligibleWhileUpdateOpen(LinRegState.Failed, false))
        // Cleared is excluded only while the update is open (RANK1 unless Failed)
        assertFalse(recoveryEligibleWhileUpdateOpen(LinRegState.Cleared, true))
        assertTrue(recoveryEligibleWhileUpdateOpen(LinRegState.Cleared, false))
        // Still-trying lines are excluded only while the update is open
        assertFalse(recoveryEligibleWhileUpdateOpen(LinRegState.Progress, true))
        assertTrue(recoveryEligibleWhileUpdateOpen(LinRegState.Progress, false))
        assertFalse(recoveryEligibleWhileUpdateOpen(LinRegState.Refreshing, true))
        assertTrue(recoveryEligibleWhileUpdateOpen(LinRegState.Refreshing, false))
        assertFalse(recoveryEligibleWhileUpdateOpen(LinRegState.None, true))
        assertTrue(recoveryEligibleWhileUpdateOpen(LinRegState.None, false))
        // Unknown state stays eligible (fail-closed recovery)
        assertTrue(recoveryEligibleWhileUpdateOpen(null, true))
    }
}
