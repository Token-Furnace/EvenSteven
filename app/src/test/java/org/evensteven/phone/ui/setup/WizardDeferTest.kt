package org.evensteven.phone.ui.setup

import org.evensteven.phone.ui.HeldTextRow
import org.evensteven.phone.ui.IncomingIntentEvent
import org.evensteven.phone.ui.ShareRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1542: the wizard stands aside for something waiting and comes back at the next start. */
class WizardDeferTest {

    private fun snapshot(
        roleHeld: Boolean = false,
        granted: Set<String> = emptySet(),
        smsHeld: Boolean = false,
        textingApp: String? = "Texting",
    ) = SetupSnapshot(34, true, roleHeld, granted, true, smsHeld, textingApp)

    private val all = SetupDecisions.wizardPermissions(34).toSet()

    @Test
    fun wizardStandsAsideForEachWaitingKind() {
        val auto = true
        assertFalse(SetupDecisions.wizardShows(auto, deferred = false, setOf("call:1")))
        assertFalse(SetupDecisions.wizardShows(auto, deferred = false, setOf("event:7")))
        assertFalse(SetupDecisions.wizardShows(auto, deferred = false, setOf("share:d:u:c")))
        assertFalse(SetupDecisions.wizardShows(auto, deferred = false, setOf("held:3:t")))
        assertFalse(SetupDecisions.wizardShows(auto, deferred = false, setOf("call:1", "event:7", "share:d:u:c", "held:3:t")))
    }

    @Test
    fun wizardShowsOnlyWhenNothingWaitsAndItIsOwed() {
        assertTrue(SetupDecisions.wizardShows(auto = true, deferred = false, emptySet()))
        assertFalse(SetupDecisions.wizardShows(auto = true, deferred = true, emptySet()))
        assertFalse(SetupDecisions.wizardShows(auto = false, deferred = false, emptySet()))
        assertFalse(SetupDecisions.wizardShows(auto = false, deferred = true, setOf("call:1")))
    }

    @Test
    fun wizardPendingNamesCallNumberShareAndMessage() {
        val event = IncomingIntentEvent(id = 7, dialNumber = "123")
        val share = ShareRequest(streamUri = "u", caption = "c", deliveryId = "d")
        val held = HeldTextRow(sender = "s", body = "b", reason = "r", trace = "t", id = 3L)
        assertEquals(setOf("event:7"), SetupDecisions.wizardPending(event, null, null, null, null))
        assertEquals(setOf("share:d:u:c"), SetupDecisions.wizardPending(null, share, null, null, null))
        assertEquals(setOf("held:3:t"), SetupDecisions.wizardPending(null, null, held, null, null))
        assertEquals(setOf("call:1"), SetupDecisions.wizardPending(null, null, null, "1", null))
        assertEquals(setOf("call:1", "call:2"), SetupDecisions.wizardPending(null, null, null, "1", "2"))
        assertTrue(SetupDecisions.wizardPending(null, null, null, null, null).isEmpty())
        val allWaiting = SetupDecisions.wizardPending(event, share, held, "1", "2")
        assertEquals(setOf("event:7", "share:d:u:c", "held:3:t", "call:1", "call:2"), allWaiting)
    }

    @Test
    fun aSavedStepIsRestoredInsteadOfWelcome() {
        val nothing = snapshot()
        for (step in SetupStep.entries) {
            assertEquals(step, SetupDecisions.storedStep(step.name))
            val restored = SetupDecisions.shownStep(step, nothing)
            assertTrue(
                "saved $step must not rewind before itself",
                restored.ordinal >= step.ordinal,
            )
        }
        assertEquals(SetupStep.PERMISSIONS, SetupDecisions.shownStep(SetupStep.PERMISSIONS, nothing))
        assertEquals(SetupStep.WELCOME, SetupDecisions.shownStep(SetupStep.WELCOME, nothing))
        val done = snapshot(roleHeld = true, granted = all, smsHeld = true)
        assertEquals(SetupStep.SETUP, SetupDecisions.shownStep(SetupStep.PERMISSIONS, done))
        assertEquals(SetupStep.SETUP, SetupDecisions.shownStep(SetupStep.PHONE_APP, done))
    }

    @Test
    fun anUnfinishedWizardIsOwedEvenWhenNothingNeedsAStep() {
        val done = snapshot(roleHeld = true, granted = all, smsHeld = true)
        assertTrue(
            SetupDecisions.shouldAutoShow(
                seen = false,
                unfinished = true,
                freshInstall = false,
                labEnabled = false,
                snapshot = done,
            )
        )
        assertFalse(
            SetupDecisions.shouldAutoShow(
                seen = true,
                unfinished = true,
                freshInstall = true,
                labEnabled = false,
                snapshot = done,
            )
        )
        assertFalse(
            SetupDecisions.shouldAutoShow(
                seen = false,
                unfinished = true,
                freshInstall = false,
                labEnabled = true,
                snapshot = done,
            )
        )
    }
}
