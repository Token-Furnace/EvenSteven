package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1249 F1 failing-first pins: the mid-call-grant reopen outcome belongs to the
 * call whose grant produced it. A refused outcome stored during call A must
 * never gate call B (granted, ACTIVE): the Option-B card would wrongly show
 * the silent-safe persisted state for a call that never refused a reopen.
 * RED on base (outcome stored unscoped at activity level) -> GREEN with the fix.
 */
class MicReopenCrossCallTest {

    private val activity: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    @Test
    fun noticeGateUsesOutcomeOnlyForItsOwnCall() {
        assertTrue(
            "the gate must pass the outcome only when it belongs to the primary call",
            activity.contains("micReopenOutcomeFor(primary)")
        )
    }

    @Test
    fun storedOutcomeClearedWhenPrimaryCallIdChanges() {
        assertTrue(
            "a refused outcome from the previous call must not outlive a primary call change",
            activity.contains("primary?.callId != micReopenOutcomeCallId")
        )
    }

    @Test
    fun grantStoresOutcomeUnderItsCallId() {
        val seam = activity.substringAfter("private fun micGrantReopenSeam()")
        assertTrue(
            "the grant seam must associate the outcome with the granted call",
            seam.contains("micReopenOutcomeCallId = primary.callId")
        )
    }

    @Test
    fun permissionLossResetsOutcomeAssociationToo() {
        assertTrue(
            "the observed-loss reset must forget the outcome association",
            activity.contains("micReopenOutcomeCallId = null")
        )
    }

    @Test
    fun newCallResetForgetsPreviousCallReopenState() {
        assertTrue(
            "a primary call change must reset the previous call's coordinator reopen state",
            activity.contains("micReopenReset(previous")
        )
    }
}
