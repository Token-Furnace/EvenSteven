package org.evensteven.phone.voicemail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Observable regression of the VVM component lifecycle: calls recorded, activation sends zero unless manual. */
class ComponentLifecycleTest {

    private class RecordingSink : VvmLifecycleSink {
        val calls = mutableListOf<String>()
        override fun setComponents(enabled: Boolean) {
            calls += "components=$enabled"
        }
        override fun setFilter(subId: Int, activationNumber: String) {
            calls += "filter($subId,$activationNumber)"
        }
        override fun clearFilter(subId: Int) {
            calls += "clearFilter($subId)"
        }
        override fun sendActivation(subId: Int, activationNumber: String, text: String) {
            calls += "send($subId,$text)"
        }
    }

    private val telus = VoicemailCarrier("7723", "Activate:pv=11;ct=;pt=5499;", "Deactivate:pv=11;ct=")

    @Test fun regressiveUpgradeRepairsComponentsAndFilterWithoutAnySend() {
        val sink = RecordingSink()
        reconcileLifecycle(sink, VoicemailPhase.READY, roleHeld = true, 7 to telus, subscriptionId = 7)
        assertTrue(sink.calls.contains("components=true"))
        assertTrue(sink.calls.contains("filter(7,7723)"))
        assertFalse("zero carrier activation sends during reconcile", sink.calls.any { it.startsWith("send(") })
    }

    @Test fun awaitingActivationReconcilesWithoutResending() {
        val sink = RecordingSink()
        reconcileLifecycle(sink, VoicemailPhase.WAITING_FOR_CARRIER, roleHeld = true, 7 to telus, subscriptionId = 7)
        assertTrue(sink.calls.contains("components=true"))
        assertFalse(sink.calls.any { it.startsWith("send(") })
    }

    @Test fun optOutDisablesAndClearsEvenWithTheRole() {
        val sink = RecordingSink()
        reconcileLifecycle(sink, VoicemailPhase.OFF, roleHeld = true, null, subscriptionId = 7)
        assertTrue(sink.calls.contains("components=false"))
        assertTrue(sink.calls.contains("clearFilter(7)"))
        assertFalse(sink.calls.any { it.startsWith("send(") })
    }

    @Test fun roleLossDisablesAndClearsThePersistedOptIn() {
        val sink = RecordingSink()
        reconcileLifecycle(sink, VoicemailPhase.READY, roleHeld = false, 7 to telus, subscriptionId = 7)
        assertTrue(sink.calls.contains("components=false"))
        assertTrue(sink.calls.contains("clearFilter(7)"))
        assertFalse(sink.calls.any { it.startsWith("send(") })
        val awaiting = RecordingSink()
        reconcileLifecycle(awaiting, VoicemailPhase.WAITING_FOR_CARRIER, roleHeld = false, 7 to telus, subscriptionId = 7)
        assertTrue(awaiting.calls.contains("components=false"))
    }

    @Test fun freshInstallStaysDisabled() {
        val sink = RecordingSink()
        reconcileLifecycle(sink, VoicemailPhase.OFF, roleHeld = false, null, subscriptionId = -1)
        assertTrue(sink.calls.contains("components=false"))
        assertFalse(sink.calls.any { it.startsWith("send(") })
    }

    @Test fun manualActivationPositiveControlObservesTheSend() {
        val sink = RecordingSink()
        manualActivation(sink, 7, telus)
        assertTrue(sink.calls.contains("components=true"))
        assertTrue(sink.calls.contains("filter(7,7723)"))
        assertTrue(sink.calls.any { it.startsWith("send(7,Activate") })
    }

    @Test fun confirmationCanOnlyActivateTheReviewedLine() {
        val sink = RecordingSink()
        val refused = VoicemailState(
            phase = VoicemailPhase.READY,
            subscriptionId = 7,
            problem = VoicemailProblem.LOGIN_REFUSED,
        )
        fun retry(
            current: VoicemailState = refused,
            roleHeld: Boolean = true,
            sims: List<Pair<Int, VoicemailCarrier>> = listOf(7 to telus),
        ) = retryActivation(refused, current, roleHeld, sims) { id, carrier ->
            manualActivation(sink, id, carrier)
        }

        assertEquals(RetryIssue.NOT_DEFAULT, retry(roleHeld = false))
        assertEquals(RetryIssue.STALE, retry(refused.copy(problem = null)))
        assertEquals(RetryIssue.STALE, retry(refused.copy(subscriptionId = 8)))
        assertEquals(RetryIssue.SIM_UNAVAILABLE, retry(sims = emptyList()))
        assertEquals(RetryIssue.SIM_UNAVAILABLE, retry(sims = listOf(8 to telus)))
        assertEquals(RetryIssue.AMBIGUOUS, retry(sims = listOf(8 to telus, 7 to telus)))
        assertTrue(sink.calls.isEmpty())
        assertEquals(null, retry())
        assertEquals(1, sink.calls.count { it.startsWith("send(7,Activate") })
    }
}
