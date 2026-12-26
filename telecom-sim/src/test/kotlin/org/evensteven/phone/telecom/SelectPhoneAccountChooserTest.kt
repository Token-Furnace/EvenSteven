package org.evensteven.phone.telecom

import org.junit.Assert.assertEquals
import org.junit.Test

class SelectPhoneAccountChooserTest {

    @Test
    fun emptyCandidates_fails() {
        assertEquals(
            SelectPhoneAccountDecision.FailCall,
            choosePhoneAccount(candidateIds = emptyList(), preferredId = null, isEmergency = false)
        )
    }

    @Test
    fun singleCandidate_autoSelectsIt() {
        assertEquals(
            SelectPhoneAccountDecision.AutoSelect("sim-a"),
            choosePhoneAccount(candidateIds = listOf("sim-a"), preferredId = null, isEmergency = false)
        )
    }

    @Test
    fun multipleCandidates_preferredPresent_autoSelectsPreferred() {
        assertEquals(
            SelectPhoneAccountDecision.AutoSelect("sim-b"),
            choosePhoneAccount(
                candidateIds = listOf("sim-a", "sim-b", "sim-c"),
                preferredId = "sim-b",
                isEmergency = false
            )
        )
    }

    @Test
    fun multipleCandidates_noPreferred_promptsUser() {
        assertEquals(
            SelectPhoneAccountDecision.PromptUser,
            choosePhoneAccount(
                candidateIds = listOf("sim-a", "sim-b"),
                preferredId = null,
                isEmergency = false
            )
        )
    }

    @Test
    fun emergency_multipleCandidates_autoSelectsFirstNeverPrompts() {
        assertEquals(
            SelectPhoneAccountDecision.AutoSelect("sim-a"),
            choosePhoneAccount(
                candidateIds = listOf("sim-a", "sim-b"),
                preferredId = null,
                isEmergency = true
            )
        )
    }

    @Test
    fun emergency_emptyCandidates_fails() {
        // No candidate exists to dial on; emergency cannot conjure one.
        assertEquals(
            SelectPhoneAccountDecision.FailCall,
            choosePhoneAccount(candidateIds = emptyList(), preferredId = null, isEmergency = true)
        )
    }

    @Test
    fun preferredNotAmongCandidates_multiple_promptsUser() {
        assertEquals(
            SelectPhoneAccountDecision.PromptUser,
            choosePhoneAccount(
                candidateIds = listOf("sim-a", "sim-b"),
                preferredId = "sim-missing",
                isEmergency = false
            )
        )
    }

    @Test
    fun preferredNotAmongCandidates_single_autoSelectsSingle() {
        assertEquals(
            SelectPhoneAccountDecision.AutoSelect("sim-a"),
            choosePhoneAccount(
                candidateIds = listOf("sim-a"),
                preferredId = "sim-missing",
                isEmergency = false
            )
        )
    }
}
