package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Test

class PushWakeDecisionTest {

    @Test
    fun messageAction_withoutHints_wakesMessage() {
        assertEquals(
            PushWakeDecision.WAKE_MESSAGE,
            PushWakeDecision.decide(action = UnifiedPushConstants.ACTION_MESSAGE)
        )
    }

    @Test
    fun messageAction_withMessageKind_wakesMessage() {
        assertEquals(
            PushWakeDecision.WAKE_MESSAGE,
            PushWakeDecision.decide(
                action = UnifiedPushConstants.ACTION_MESSAGE,
                event = "message"
            )
        )
        assertEquals(
            PushWakeDecision.WAKE_MESSAGE,
            PushWakeDecision.decide(
                action = UnifiedPushConstants.ACTION_MESSAGE,
                messageClass = " MESSAGE "
            )
        )
    }

    @Test
    fun messageAction_withCallKind_wakesCall() {
        assertEquals(
            PushWakeDecision.WAKE_CALL,
            PushWakeDecision.decide(
                action = UnifiedPushConstants.ACTION_MESSAGE,
                event = "call"
            )
        )
        assertEquals(
            PushWakeDecision.WAKE_CALL,
            PushWakeDecision.decide(
                action = UnifiedPushConstants.ACTION_MESSAGE,
                messageClass = "CALL"
            )
        )
        // messageClass takes precedence over event when both are supplied.
        assertEquals(
            PushWakeDecision.WAKE_CALL,
            PushWakeDecision.decide(
                action = UnifiedPushConstants.ACTION_MESSAGE,
                event = "message",
                messageClass = "call"
            )
        )
    }

    @Test
    fun lifecycleActions_areIgnored() {
        assertEquals(PushWakeDecision.IGNORE, PushWakeDecision.decide(UnifiedPushConstants.ACTION_NEW_ENDPOINT))
        assertEquals(PushWakeDecision.IGNORE, PushWakeDecision.decide(UnifiedPushConstants.ACTION_REGISTRATION_FAILED))
        assertEquals(PushWakeDecision.IGNORE, PushWakeDecision.decide(UnifiedPushConstants.ACTION_UNREGISTERED))
    }

    @Test
    fun missingOrUnknownAction_isIgnored() {
        assertEquals(PushWakeDecision.IGNORE, PushWakeDecision.decide(action = null))
        assertEquals(PushWakeDecision.IGNORE, PushWakeDecision.decide(action = ""))
        assertEquals(PushWakeDecision.IGNORE, PushWakeDecision.decide(action = "org.example.UNKNOWN"))
    }

    @Test
    fun unknownOrBlankKinds_defaultToWakeMessageConservatively() {
        // Unknown kind hints on a MESSAGE action wake as WAKE_MESSAGE
        // (never drop a wake on an unrecognized hint).
        assertEquals(
            PushWakeDecision.WAKE_MESSAGE,
            PushWakeDecision.decide(
                action = UnifiedPushConstants.ACTION_MESSAGE,
                messageClass = "unknown-kind"
            )
        )
        assertEquals(
            PushWakeDecision.WAKE_MESSAGE,
            PushWakeDecision.decide(
                action = UnifiedPushConstants.ACTION_MESSAGE,
                event = "unknown-event"
            )
        )
        assertEquals(
            PushWakeDecision.WAKE_MESSAGE,
            PushWakeDecision.decide(
                action = UnifiedPushConstants.ACTION_MESSAGE,
                event = "   ",
                messageClass = ""
            )
        )
    }
}
